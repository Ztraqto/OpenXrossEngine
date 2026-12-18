package com.ztraqto.openxross.core.eeob;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Chooses how the master key is protected. Default order (first available wins):
 * external key file, Windows DPAPI, systemd-creds + TPM2, user-profile key file,
 * store key file (containers only). {@code XROSS_EEOB_SEALER} forces one sealer.
 */
final class EeobSealers {
    static final String OVERRIDE_ENVIRONMENT = "XROSS_EEOB_SEALER";

    private final List<EeobKeySealer> known;
    private final Map<String, String> environment;

    private EeobSealers(List<EeobKeySealer> known, Map<String, String> environment) {
        this.known = List.copyOf(known);
        this.environment = environment;
    }

    static EeobSealers system() {
        Map<String, String> environment = System.getenv();
        return new EeobSealers(List.of(
                new ExternalKeySealer(environment),
                new DpapiKeySealer(),
                new SystemdCredsKeySealer(),
                LocalFileKeySealer.home(environment),
                LocalFileKeySealer.store()
        ), environment);
    }

    /** For tests: a fixed sealer list and environment. */
    static EeobSealers of(List<EeobKeySealer> sealers, Map<String, String> environment) {
        return new EeobSealers(sealers, environment);
    }

    Optional<EeobKeySealer> byId(String id) {
        return known.stream().filter(sealer -> sealer.id().equals(id)).findFirst();
    }

    /** Candidates for a new store, best first. */
    List<EeobKeySealer> provisioningOrder() throws EeobException {
        String forced = environment.get(OVERRIDE_ENVIRONMENT);
        if (forced != null && !forced.isBlank() && !"auto".equalsIgnoreCase(forced.trim())) {
            String id = forced.trim().toLowerCase(Locale.ROOT);
            EeobKeySealer sealer = byId(id).orElseThrow(() -> new EeobException(
                    OVERRIDE_ENVIRONMENT + "=" + EeobPaths.safeEcho(id) + " is not a known EEOB sealer."));
            if (!sealer.available()) throw new EeobException("EEOB sealer " + id + " is not available on this host.");
            return List.of(sealer);
        }
        boolean container = inContainer();
        List<EeobKeySealer> ordered = new ArrayList<>();
        for (EeobKeySealer sealer : known) {
            if (LocalFileKeySealer.HOME_ID.equals(sealer.id()) && container) continue;
            if (LocalFileKeySealer.STORE_ID.equals(sealer.id()) && !container) continue;
            if (sealer.available()) ordered.add(sealer);
        }
        if (ordered.isEmpty()) throw new EeobException("No EEOB key protection is available on this host.");
        return ordered;
    }

    boolean inContainer() {
        return Files.exists(Path.of("/.dockerenv"))
                || Files.exists(Path.of("/run/.containerenv"))
                || (environment.get("container") != null && !environment.get("container").isBlank());
    }
}
