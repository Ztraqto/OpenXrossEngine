package com.ztraqto.openxross.launcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.runtime.XrossRole;
import com.ztraqto.openxross.config.XrossClusterConfiguration;
import com.ztraqto.openxross.config.XrossClusterMode;
import com.ztraqto.openxross.config.XrossConfiguration;
import com.ztraqto.openxross.db.RemoteXrossDbClient;
import com.ztraqto.openxross.runtime.cluster.QuiclusterRequests;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/** Explicit enrollment before any Discord shard session is started. */
final class QuiclusterLauncher {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private QuiclusterLauncher() { }

    static XrossConfiguration enroll(XrossConfiguration configuration, Path configPath) throws Exception {
        if (!configuration.hasRole(XrossRole.BOT) || configuration.hasRole(XrossRole.DATABASE)
                || !configuration.systemPlugins().usesBuiltinXrossDb()) {
            throw new IllegalArgumentException("--quicluster requires --mode=bot and a configured remote built-in XrossDB endpoint");
        }
        String applicationId = applicationId(configuration.discordToken());
        Path receipt = receiptPath(configPath);
        try (var database = new RemoteXrossDbClient(configuration.database())) {
            database.verifyConnection();
            QuiclusterRequests requests = new QuiclusterRequests(database, System::currentTimeMillis);
            QuiclusterRequests.Request request = null;
            if (Files.isRegularFile(receipt)) {
                var saved = MAPPER.readTree(receipt.toFile());
                if (!applicationId.equals(saved.path("applicationId").asText())) throw new IllegalStateException("Quicluster receipt belongs to another Discord application");
                request = requests.read(saved.path("id").asText()).orElse(null);
                if (request != null && !applicationId.equals(request.applicationId())) throw new IllegalStateException("Quicluster application identity changed");
                if (request != null && request.nodeId() == null && request.expiresAt() <= System.currentTimeMillis()) request = null;
            }
            if (request == null) {
                request = requests.create(applicationId, 900_000);
                Path temporary = Files.createTempFile(receipt.getParent(), "quicluster-", ".tmp");
                try {
                    MAPPER.writeValue(temporary.toFile(), request);
                    Files.move(temporary, receipt, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            System.out.println("Xross Quicluster request: " + request.id() + ". Approve this ID in the existing bot's Xross Console (15-minute expiry). No bot token is transferred.");
            while (request.nodeId() == null) {
                if (request.expiresAt() <= System.currentTimeMillis()) throw new IllegalStateException("Quicluster expired; run --quicluster again to retry");
                Thread.sleep(2000);
                request = requests.read(request.id()).orElseThrow(() -> new IllegalStateException("Quicluster request was removed; remove the local receipt and retry"));
            }
            requests.requireActiveCluster(request.clusterId());
            requests.requireUniqueCluster(applicationId, request.clusterId());
            var policy = request.policy();
            if (policy == null) throw new IllegalStateException("Approval lacks AUTO coordination settings; remove the local receipt and request approval again");
            var cluster = XrossClusterConfiguration.builder().mode(XrossClusterMode.AUTO)
                    .clusterId(request.clusterId()).nodeId(request.nodeId()).leaderEligible(false)
                    .heartbeatSeconds(policy.heartbeatSeconds()).nodeTimeoutSeconds(policy.nodeTimeoutSeconds())
                    .coordinationLossTimeoutSeconds(policy.coordinationLossTimeoutSeconds()).leaderLeaseSeconds(policy.leaderLeaseSeconds())
                    .reconcileSeconds(policy.reconcileSeconds()).joinTimeoutSeconds(Math.max(policy.joinTimeoutSeconds(), policy.nodeTimeoutSeconds()))
                    .transitionTimeoutSeconds(policy.transitionTimeoutSeconds()).startupLeaseSeconds(policy.startupLeaseSeconds()).build();
            System.out.println("Xross Quicluster approved: cluster=" + request.clusterId() + ", node=" + request.nodeId() + ". Starting AUTO assignment. Reuse --quicluster on restart.");
            return configuration.withCluster(cluster);
        }
    }

    static Path receiptPath(Path configPath) {
        Path normalized = configPath.toAbsolutePath().normalize();
        Path receipt = normalized.resolveSibling(normalized.getFileName() + ".quicluster.json");
        Path legacy = normalized.resolveSibling(normalized.getFileName() + ".quick-join.json");
        return !Files.exists(receipt) && Files.isRegularFile(legacy) ? legacy : receipt;
    }

    private static String applicationId(String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://discord.com/api/v10/oauth2/applications/@me"))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bot " + token).GET().build();
        var response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
                .send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Could not verify locally configured Discord bot token (HTTP " + response.statusCode() + ")");
            byte[] bytes = body.readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw new IOException("Discord application response too large");
            String id = MAPPER.readTree(bytes).path("id").asText();
            if (!id.matches("[0-9]{1,20}")) throw new IOException("Discord returned invalid application identity");
            return id;
        }
    }
}
