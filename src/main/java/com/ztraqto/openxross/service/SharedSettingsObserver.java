package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.ztraqto.openxross.api.database.*;
import com.ztraqto.openxross.api.settings.GuildSettingDefinition;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** Bounded, read-only reconciliation of settings and existing per-node listeners. */
final class SharedSettingsObserver {
    static final int PAGE_SIZE = 100;
    private final XrossDbClient database;
    private final String namespace;
    private final Supplier<List<GuildSettingDefinition>> definitions;
    private final BiConsumer<Long, Map<String, JsonNode>> changed;
    private final Map<Long, Map<String, JsonNode>> snapshots = new HashMap<>();
    private final Set<Long> seen = new HashSet<>();
    private final Deque<Long> missing = new ArrayDeque<>();
    private String cursor;

    SharedSettingsObserver(XrossDbClient database, String namespace,
                           Supplier<List<GuildSettingDefinition>> definitions,
                           BiConsumer<Long, Map<String, JsonNode>> changed) {
        this.database = database;
        this.namespace = namespace;
        this.definitions = definitions;
        this.changed = changed;
    }

    /** Local commits are already notified by the settings service. */
    synchronized void committed(long id, JsonNode payload) {
        var observedDefinitions = definitions.get();
        if (!observedDefinitions.isEmpty()) snapshots.put(id, effective(payload, observedDefinitions));
    }

    synchronized void poll() {
        if (definitions.get().isEmpty()) {
            clear();
            return;
        }
        // Confirm deletions directly: a paged scan is not a transaction snapshot.
        // Keep a failed item queued and never infer deletion from a failed read.
        if (!missing.isEmpty()) {
            for (int n = 0; n < PAGE_SIZE && !missing.isEmpty(); n++) {
                long id = missing.peekFirst();
                var record = database.read(new XrossDbKey(namespace, "values", Long.toString(id)));
                accept(id, record.map(XrossDbRecord::payload).orElse(JsonNodeFactory.instance.objectNode()), record.isEmpty());
                missing.removeFirst();
            }
            return;
        }
        var page = database.scanPage(namespace, "values", cursor, PAGE_SIZE);
        for (var record : page.records()) {
            long id;
            try { id = Long.parseLong(record.key().key()); }
            catch (NumberFormatException invalid) { continue; }
            if (id <= 0) continue;
            seen.add(id);
            accept(id, record.payload());
        }
        cursor = page.nextKey();
        if (cursor == null) {
            snapshots.keySet().stream().filter(id -> !seen.contains(id)).forEach(missing::addLast);
            seen.clear();
        }
    }

    private void accept(long id, JsonNode payload) {
        accept(id, payload, false);
    }

    private void accept(long id, JsonNode payload, boolean deleted) {
        var currentDefinitions = definitions.get();
        Map<String, JsonNode> next = effective(payload, currentDefinitions);
        Map<String, JsonNode> previous = snapshots.put(id, next);
        Map<String, JsonNode> delta = new LinkedHashMap<>();
        for (var definition : currentDefinitions) {
            JsonNode value = next.get(definition.key());
            JsonNode before = previous == null ? definition.defaultValue()
                    : previous.getOrDefault(definition.key(), definition.defaultValue());
            if (!Objects.equals(value, before)) delta.put(definition.key(), value.deepCopy());
        }
        // A listener may recreate the record; don't erase its new committed snapshot afterward.
        if (deleted) snapshots.remove(id);
        if (!delta.isEmpty()) changed.accept(id, Map.copyOf(delta));
    }

    private Map<String, JsonNode> effective(JsonNode payload, List<GuildSettingDefinition> currentDefinitions) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        JsonNode values = payload.path("values");
        for (var definition : currentDefinitions) {
            JsonNode value = definition.defaultValue();
            if (values.has(definition.key())) {
                try { value = definition.validate(values.get(definition.key())); }
                catch (IllegalArgumentException invalid) {
                    // Match getValues(): malformed stored fields resolve to their default.
                }
            }
            result.put(definition.key(), value.deepCopy());
        }
        return Map.copyOf(result);
    }

    synchronized void clear() {
        snapshots.clear();
        seen.clear();
        missing.clear();
        cursor = null;
    }
}
