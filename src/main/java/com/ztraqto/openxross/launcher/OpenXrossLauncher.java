package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.config.XrossArguments;
import com.ztraqto.openxross.config.XrossLocalConfiguration;
import com.ztraqto.openxross.core.eeob.EeobRuntime;
import com.ztraqto.openxross.service.sync.CommandAutoSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Minimal standalone launcher for OpenXrossEngine. */
public final class OpenXrossLauncher {
    private static final Logger logger = LoggerFactory.getLogger(OpenXrossLauncher.class);

    private OpenXrossLauncher() {
    }

    public static void main(String[] args) {
        Thread.currentThread().setName("OpenXross-Main");
        byte[] candidateState = null;
        try {
            List<String> engineArguments = new ArrayList<>(Arrays.asList(args));
            if (engineArguments.remove("--supervisor")) {
                boolean previous = engineArguments.remove("--supervisor-previous");
                if (System.getenv(SupervisorLink.PORT_ENV) != null) throw new IllegalArgumentException("Nested Supervisor is not supported");
                if (engineArguments.contains("--check-config") || engineArguments.contains("--eeob-status") || engineArguments.contains("--eeob-rollback") || engineArguments.contains("--eeob-disable")) {
                    throw new IllegalArgumentException("Run one-shot maintenance commands without --supervisor");
                }
                System.exit(new Supervisor(previous).run(engineArguments));
                return;
            }
            if (engineArguments.remove("--supervisor-previous")) throw new IllegalArgumentException("--supervisor-previous requires --supervisor");
            SupervisorLink supervisor = SupervisorLink.connect();
            boolean standby = supervisor != null && supervisor.isStandby();
            boolean checkConfiguration = engineArguments.remove("--check-config");
            boolean quicluster = removeQuiclusterOption(engineArguments);
            boolean eeobStatus = engineArguments.remove("--eeob-status");
            boolean eeobRollback = engineArguments.remove("--eeob-rollback");
            boolean eeobDisable = engineArguments.remove("--eeob-disable");
            boolean confirmed = engineArguments.remove("--confirm");
            if (standby && (checkConfiguration || quicluster || eeobStatus || eeobRollback || eeobDisable)) {
                throw new IllegalArgumentException("Supervisor standby cannot run enrollment or one-shot maintenance commands");
            }
            if (engineArguments.remove("--sync-commands")) {
                // Forces one global slash-command sync on this start regardless of the fingerprint (1.9.4).
                System.setProperty(CommandAutoSync.FORCE_PROPERTY, "true");
            }
            if (eeobStatus || eeobRollback || eeobDisable) {
                System.exit(runEeobCommand(configPath(engineArguments), eeobStatus, eeobRollback, eeobDisable, confirmed));
                return;
            }

            EeobRuntime.setDryRun(checkConfiguration || standby);
            var configuration = XrossArguments.parse(engineArguments.toArray(String[]::new));
            if (supervisor != null && !configuration.hasRole(com.ztraqto.openxross.api.runtime.XrossRole.BOT)) {
                throw new IllegalArgumentException("Supervisor requires bot or combined mode");
            }
            if (checkConfiguration) {
                logger.info("Xross configuration is valid: {}{}", XrossLocalConfiguration.sourceFile(),
                        EeobRuntime.isActive() ? " (EEOB store)" : "");
                return;
            }

            if (standby) {
                validateSupervisorStandby(configuration);
                var preflight = configuration;
                byte[] preflightFingerprint = XrossLocalConfiguration.fingerprint();
                candidateState = supervisor.awaitActivation();
                configuration = XrossArguments.parse(engineArguments.toArray(String[]::new));
                validateSupervisorStandby(configuration);
                if (!java.security.MessageDigest.isEqual(preflightFingerprint, XrossLocalConfiguration.fingerprint()) || !sameStandbyIdentity(preflight, configuration)) {
                    throw new IllegalStateException("Supervisor candidate configuration changed while in standby");
                }
                EeobRuntime.setDryRun(false);
                configuration = XrossArguments.parse(engineArguments.toArray(String[]::new));
                validateSupervisorStandby(configuration);
                if (!java.security.MessageDigest.isEqual(preflightFingerprint, XrossLocalConfiguration.fingerprint()) || !sameStandbyIdentity(preflight, configuration)) {
                    throw new IllegalStateException("Supervisor candidate configuration changed during activation");
                }
            }

            if (quicluster) configuration = QuiclusterLauncher.enroll(configuration, configPath(engineArguments));
            XrossEngine engine = new XrossEngine();
            if (candidateState != null) engine.prepareSupervisorHandoff(candidateState);
            Runtime.getRuntime().addShutdownHook(new Thread(engine::stop, "OpenXross-Shutdown-Hook"));
            engine.start(configuration);
            if (supervisor != null) supervisor.ready(engine);
        } catch (Exception exception) {
            if (candidateState != null) java.util.Arrays.fill(candidateState, (byte) 0);
            logger.error("OpenXrossEngine failed to start.", exception);
            System.exit(1);
        } finally {
            if (candidateState != null) java.util.Arrays.fill(candidateState, (byte) 0);
        }
    }

    static void validateSupervisorStandby(com.ztraqto.openxross.config.XrossConfiguration config) {
        if (!config.hasRole(com.ztraqto.openxross.api.runtime.XrossRole.BOT) ||
                config.hasRole(com.ztraqto.openxross.api.runtime.XrossRole.DATABASE) || config.cluster().enabled() ||
                config.shards().mode() != com.ztraqto.openxross.config.XrossShardMode.FIXED || config.shards().autoScaleEnabled() ||
                config.shards().shardIds().size() != config.shards().totalShards()) {
            throw new IllegalArgumentException("Supervisor standby currently requires Bot-only mode and a fixed, fully owned standalone topology");
        }
    }

    static boolean sameStandbyIdentity(com.ztraqto.openxross.config.XrossConfiguration before, com.ztraqto.openxross.config.XrossConfiguration after) {
        return java.util.Objects.equals(before.discordToken(), after.discordToken()) &&
                java.util.Objects.equals(before.database().serverUrl(), after.database().serverUrl()) &&
                before.database().port() == after.database().port() &&
                java.util.Objects.equals(before.database().authToken(), after.database().authToken()) &&
                java.util.Objects.equals(before.database().postgresUrl(), after.database().postgresUrl()) &&
                java.util.Objects.equals(before.database().postgresUser(), after.database().postgresUser()) &&
                java.util.Objects.equals(before.database().postgresPassword(), after.database().postgresPassword()) &&
                java.util.Objects.equals(before.editor().signingSecret(), after.editor().signingSecret()) &&
                before.database().backend() == after.database().backend() &&
                before.shards().totalShards() == after.shards().totalShards() &&
                before.shards().shardIds().equals(after.shards().shardIds());
    }

    static boolean removeQuiclusterOption(List<String> arguments) {
        return arguments.remove("--quicluster") | arguments.remove("--quick-join");
    }

    private static int runEeobCommand(Path config, boolean status, boolean rollback, boolean disable, boolean confirmed) {
        try {
            if (status) {
                System.out.println(EeobRuntime.status(config));
            } else if (rollback) {
                long generation = EeobRuntime.rollback(config);
                System.out.println("EEOB rolled back to generation " + generation
                        + ". Run --eeob-rollback again to return to the newer generation.");
            } else if (!confirmed) {
                System.out.println("--eeob-disable writes every EEOB-protected file back as PLAINTEXT and deletes the store.");
                System.out.println("Re-run with --eeob-disable --confirm to proceed.");
                return 2;
            } else {
                List<Path> restored = EeobRuntime.disable(config);
                System.out.println("EEOB disabled. Restored plaintext files:");
                restored.forEach(path -> System.out.println("  " + path));
                System.out.println("Remove \"eeob\": true from the configuration, or the next start encrypts the files again.");
            }
            return 0;
        } catch (Exception exception) {
            System.err.println("EEOB command failed: " + exception.getMessage());
            return 1;
        }
    }

    private static Path configPath(List<String> arguments) {
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (argument.startsWith("--config=")) return Path.of(argument.substring("--config=".length()));
            if ("--config".equals(argument) && index + 1 < arguments.size()) return Path.of(arguments.get(index + 1));
        }
        return Path.of(XrossLocalConfiguration.DEFAULT_FILE_NAME);
    }
}
