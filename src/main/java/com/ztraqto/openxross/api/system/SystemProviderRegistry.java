package com.ztraqto.openxross.api.system;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe registry populated by system plugins. */
public final class SystemProviderRegistry {

    private final Map<Class<?>, Map<String, XrossSystemProvider>> providers = new ConcurrentHashMap<>();
    private final Map<ProviderKey, String> owners = new LinkedHashMap<>();
    private final ThreadLocal<String> registrationOwner = new ThreadLocal<>();
    private volatile boolean sealed;
    private int runtimeMutationDepth;

    public synchronized <T extends XrossSystemProvider> void register(Class<T> contract, T provider) {
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(provider, "provider");
        if (sealed && runtimeMutationDepth == 0) {
            throw new IllegalStateException("System provider registry is sealed after bootstrap.");
        }
        if (!contract.isInstance(provider)) {
            throw new IllegalArgumentException("Provider does not implement " + contract.getName());
        }
        String id = normalizeId(provider.id());
        Map<String, XrossSystemProvider> typed = providers.computeIfAbsent(contract, ignored -> new LinkedHashMap<>());
        if (typed.putIfAbsent(id, provider) != null) {
            throw new IllegalStateException("Duplicate system provider " + contract.getSimpleName() + ":" + id);
        }
        String owner = registrationOwner.get();
        owners.put(new ProviderKey(contract, id), owner == null ? "__unowned__" : owner);
    }

    public synchronized <T extends XrossSystemProvider> Optional<T> find(Class<T> contract, String id) {
        Objects.requireNonNull(contract, "contract");
        String normalized = normalizeId(id);
        Map<String, XrossSystemProvider> typed = providers.get(contract);
        if (typed == null) return Optional.empty();
        XrossSystemProvider provider = typed.get(normalized);
        return provider == null ? Optional.empty() : Optional.of(contract.cast(provider));
    }

    public <T extends XrossSystemProvider> T require(Class<T> contract, String id) {
        return find(contract, id).orElseThrow(() -> new IllegalStateException(
                "Required system provider is not registered: " + contract.getSimpleName() + ":" + id
        ));
    }

    public synchronized <T extends XrossSystemProvider> List<T> list(Class<T> contract) {
        Map<String, XrossSystemProvider> typed = providers.get(contract);
        if (typed == null) return List.of();
        List<T> values = new ArrayList<>();
        typed.values().forEach(provider -> values.add(contract.cast(provider)));
        values.sort(Comparator.comparingInt(XrossSystemProvider::priority).reversed().thenComparing(XrossSystemProvider::id));
        return List.copyOf(values);
    }

    /** Creates a rollback point so a failing plugin cannot leave partial providers behind. */
    public synchronized Snapshot checkpoint() {
        Map<Class<?>, Map<String, XrossSystemProvider>> copy = new LinkedHashMap<>();
        providers.forEach((contract, typed) -> copy.put(contract, new LinkedHashMap<>(typed)));
        return new Snapshot(copy, new LinkedHashMap<>(owners), sealed);
    }

    public synchronized void restore(Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        providers.clear();
        snapshot.providers.forEach((contract, typed) -> providers.put(contract, new LinkedHashMap<>(typed)));
        owners.clear();
        owners.putAll(snapshot.owners);
        sealed = snapshot.sealed;
    }

    /** Associates registrations on the current thread with one system-plugin id. */
    public RegistrationScope openRegistrationScope(String owner) {
        String normalized = normalizeId(owner);
        String previous = registrationOwner.get();
        registrationOwner.set(normalized);
        return new RegistrationScope(previous);
    }

    /**
     * Opens the narrow mutation window used by SystemPluginManager during a
     * declared-safe runtime overwrite. Normal callers still see a sealed registry.
     */
    public synchronized RuntimeMutation openRuntimeMutation() {
        runtimeMutationDepth++;
        return new RuntimeMutation();
    }

    /** Removes every provider registered by one system plugin. */
    public synchronized int removeOwner(String owner) {
        String normalized = normalizeId(owner);
        if (sealed && runtimeMutationDepth == 0) {
            throw new IllegalStateException("Provider owners can only be removed during a runtime mutation.");
        }
        List<ProviderKey> keys = owners.entrySet().stream()
                .filter(entry -> normalized.equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
        for (ProviderKey key : keys) {
            Map<String, XrossSystemProvider> typed = providers.get(key.contract());
            if (typed != null) {
                typed.remove(key.id());
                if (typed.isEmpty()) providers.remove(key.contract());
            }
            owners.remove(key);
        }
        return keys.size();
    }

    public synchronized int ownerProviderCount(String owner) {
        String normalized = normalizeId(owner);
        return (int) owners.values().stream().filter(normalized::equals).count();
    }

    public synchronized void seal() {
        sealed = true;
    }

    public boolean isSealed() {
        return sealed;
    }

    public synchronized void clear() {
        providers.clear();
        owners.clear();
        sealed = false;
        runtimeMutationDepth = 0;
        registrationOwner.remove();
    }

    public static final class Snapshot {
        private final Map<Class<?>, Map<String, XrossSystemProvider>> providers;
        private final Map<ProviderKey, String> owners;
        private final boolean sealed;

        private Snapshot(
                Map<Class<?>, Map<String, XrossSystemProvider>> providers,
                Map<ProviderKey, String> owners,
                boolean sealed
        ) {
            this.providers = providers;
            this.owners = owners;
            this.sealed = sealed;
        }
    }

    public final class RegistrationScope implements AutoCloseable {
        private final String previous;
        private boolean closed;

        private RegistrationScope(String previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) registrationOwner.remove();
            else registrationOwner.set(previous);
        }
    }

    public final class RuntimeMutation implements AutoCloseable {
        private boolean closed;

        private RuntimeMutation() { }

        @Override
        public void close() {
            synchronized (SystemProviderRegistry.this) {
                if (closed) return;
                closed = true;
                if (runtimeMutationDepth > 0) runtimeMutationDepth--;
            }
        }
    }

    private record ProviderKey(Class<?> contract, String id) { }

    private static String normalizeId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("System provider id must not be blank.");
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9][a-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid system provider id: " + id);
        }
        return normalized;
    }
}
