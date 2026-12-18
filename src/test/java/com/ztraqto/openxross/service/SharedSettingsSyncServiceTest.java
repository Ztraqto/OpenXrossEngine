package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.database.*;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.sharding.ShardManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SharedSettingsSyncServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final XrossDbKey STATUS = new XrossDbKey("xross-core", "settings", "bot-status");

    @Test void statusChangeReachesAnotherNodeWithoutRestartOrWriteback() {
        MemoryDb db = new MemoryDb();
        BotStatusService a = status(db), b = status(db);
        AtomicReference<Activity> presence = new AtomicReference<>();
        ShardManager manager = (ShardManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ShardManager.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getGuildCache", "getUserCache" -> Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{method.getReturnType()}, (cache, operation, values) ->
                                    operation.getName().equals("size") ? 0L : null);
                    case "getShardsRunning" -> 1;
                    case "setActivity" -> { presence.set((Activity) args[0]); yield null; }
                    default -> null;
                });
        // No Discord gateway connection is needed: this checks the actual presence update call.
        b.attach(manager);
        try {
            a.setTemplate("Shared status");
            int writes = db.writes;
            sync(db, b).syncOnce();
            assertEquals("Shared status", b.getTemplate());
            assertEquals("Shared status", presence.get().getName());
            assertEquals(writes, db.writes);
        } finally { b.shutdown(); }
    }

    @Test void failedOrMalformedStatusReadKeepsLastKnownAndRecovers() {
        MemoryDb db = new MemoryDb();
        BotStatusService a = status(db), b = status(db);
        a.setTemplate("known"); b.refreshSharedTemplate();
        a.setTemplate("next"); db.failReads = true;
        sync(db, b).syncOnce(); assertEquals("known", b.getTemplate());
        db.failReads = false; b.refreshSharedTemplate(); assertEquals("next", b.getTemplate());
        db.write(STATUS, JSON.createObjectNode().put("template", " "));
        sync(db, b).syncOnce(); assertEquals("next", b.getTemplate());
        db.delete(STATUS); b.refreshSharedTemplate();
        assertEquals(BotStatusService.DEFAULT_TEMPLATE, b.getTemplate());
    }

    @Test void guildAndUserChangesNotifyEachNodesListenersOnce() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService ga = new GuildSettingsService(db), gb = new GuildSettingsService(db);
        UserSettingsService ua = new UserSettingsService(db), ub = new UserSettingsService(db);
        List<String> local = new ArrayList<>(), remote = new ArrayList<>();
        ga.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, v) -> local.add("g:" + v.asText()));
        ua.registerListener("test", UserSettingsService.LANGUAGE_PREFERENCE_KEY, (id, v) -> local.add("u:" + v.asText()));
        gb.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, v) -> remote.add("g:" + v.asText()));
        ub.registerListener("test", UserSettingsService.LANGUAGE_PREFERENCE_KEY, (id, v) -> remote.add("u:" + v.asText()));
        ga.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        ua.setValue(2, UserSettingsService.LANGUAGE_PREFERENCE_KEY, JSON.getNodeFactory().textNode("ja"));
        ga.refreshSharedSettings(); ua.refreshSharedSettings();
        gb.refreshSharedSettings(); ub.refreshSharedSettings();
        gb.refreshSharedSettings(); ub.refreshSharedSettings();
        assertEquals(List.of("g:en", "u:ja"), local);
        assertEquals(local, remote);
        assertEquals("en", gb.getString(1, GuildSettingsService.LANGUAGE_KEY));
        assertEquals("ja", ub.getString(2, UserSettingsService.LANGUAGE_PREFERENCE_KEY));
    }

    @Test void resetsAndRecordDeletionsRestoreDefaultsOnRemoteNode() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        List<String> events = new ArrayList<>();
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, value) -> events.add(value.asText()));
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings();
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("ja"));
        b.refreshSharedSettings();
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings();
        db.delete(new XrossDbKey("guild-settings", "values", "1"));
        b.refreshSharedSettings(); // completes scan, queues direct confirmation
        b.refreshSharedSettings();
        b.refreshSharedSettings();
        assertEquals(List.of("en", "ja", "en", "ja"), events);
    }

    @Test void paginationNeverDropsChangesPastFirstPageAndRetriesFailedPage() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        for (int id = 1; id <= 205; id++)
            a.setValue(id, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        Set<Long> ids = new HashSet<>();
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, v) -> ids.add(id));
        b.refreshSharedSettings(); assertEquals(100, ids.size());
        db.failScans = true;
        assertThrows(IllegalStateException.class, b::refreshSharedSettings);
        db.failScans = false;
        b.refreshSharedSettings(); assertEquals(200, ids.size());
        b.refreshSharedSettings(); assertEquals(205, ids.size());
        assertEquals(100, db.maxScanLimit);
        a.setValue(205, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("ja"));
        List<String> updates = new ArrayList<>();
        b.registerListener("other", GuildSettingsService.LANGUAGE_KEY, (id, v) -> updates.add(id + ":" + v.asText()));
        for (int n = 0; n < 3; n++) b.refreshSharedSettings();
        assertEquals(List.of("205:ja"), updates);
    }

    @Test void unavailableScopeDoesNotBlockOtherScopesOrEmitFalseResets() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService guild = new GuildSettingsService(db);
        UserSettingsService user = new UserSettingsService(db);
        List<String> events = new ArrayList<>();
        user.registerListener("test", UserSettingsService.LANGUAGE_PREFERENCE_KEY, (id, v) -> events.add(v.asText()));
        new UserSettingsService(db).setValue(2, UserSettingsService.LANGUAGE_PREFERENCE_KEY, JSON.getNodeFactory().textNode("en"));
        BotStatusService status = status(db);
        db.failReads = true;
        new SharedSettingsSyncService(status, guild, user).syncOnce();
        assertEquals(List.of("en"), events);
        db.failScans = true;
        new SharedSettingsSyncService(status, guild, user).syncOnce();
        assertEquals(List.of("en"), events);
    }

    @Test void deletionConfirmationFailureRetriesAndRecreationIsNotReset() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        List<String> events = new ArrayList<>();
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, v) -> events.add(v.asText()));
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings();
        var key = new XrossDbKey("guild-settings", "values", "1");
        db.delete(key); b.refreshSharedSettings();
        db.failReads = true; assertThrows(IllegalStateException.class, b::refreshSharedSettings);
        db.failReads = false;
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings();
        assertEquals(List.of("en"), events);
    }

    @Test void listenerFailureIsIsolatedAndCannotMutateSharedSnapshot() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        List<String> events = new ArrayList<>();
        b.registerListener("broken", GuildSettingsService.LANGUAGE_KEY, (id, v) -> { throw new IllegalStateException(); });
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, v) -> events.add(v.asText()));
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings(); b.refreshSharedSettings();
        assertEquals(List.of("en"), events);
    }

    @Test void deletionListenerCanRecreateRecordWithoutDuplicateNotification() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        List<String> events = new ArrayList<>();
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, value) -> {
            events.add(value.asText());
            if (value.asText().equals("ja"))
                b.setValue(id, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        });
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        b.refreshSharedSettings();
        db.delete(new XrossDbKey("guild-settings", "values", "1"));
        for (int n = 0; n < 4; n++) b.refreshSharedSettings();
        assertEquals(List.of("en", "ja", "en"), events);
    }

    @Test void scopesWithoutListenersReadOnUseAndDoNotScan() {
        MemoryDb db = new MemoryDb();
        GuildSettingsService a = new GuildSettingsService(db), b = new GuildSettingsService(db);
        a.setValue(1, GuildSettingsService.LANGUAGE_KEY, JSON.getNodeFactory().textNode("en"));
        db.failScans = true;
        assertDoesNotThrow(b::refreshSharedSettings);
        assertEquals("en", b.getString(1, GuildSettingsService.LANGUAGE_KEY));
        List<String> events = new ArrayList<>();
        b.registerListener("test", GuildSettingsService.LANGUAGE_KEY, (id, value) -> events.add(value.asText()));
        db.failScans = false;
        b.refreshSharedSettings();
        assertEquals(List.of("en"), events);
        b.unregisterListeners("test");
        db.failScans = true;
        assertDoesNotThrow(b::refreshSharedSettings);
    }

    private static BotStatusService status(MemoryDb db) {
        BotStatusService result = new BotStatusService(db);
        result.init(null);
        return result;
    }
    private static SharedSettingsSyncService sync(MemoryDb db, BotStatusService status) {
        return new SharedSettingsSyncService(status, new GuildSettingsService(db), new UserSettingsService(db));
    }

    static final class MemoryDb implements XrossDbClient {
        final Map<XrossDbKey, XrossDbRecord> records = new HashMap<>();
        boolean failReads, failScans;
        int writes, maxScanLimit;
        @Override public synchronized Optional<XrossDbRecord> read(XrossDbKey key) {
            if (failReads) throw new IllegalStateException("unavailable");
            return Optional.ofNullable(records.get(key));
        }
        @Override public synchronized XrossDbRecord write(XrossDbKey key, JsonNode payload, long expected) {
            var before = records.get(key);
            long revision = before == null ? 0 : before.revision();
            if (expected != ANY_REVISION && expected != revision) throw new XrossDbConflictException("conflict");
            var record = new XrossDbRecord(key, payload.deepCopy(), revision + 1, System.currentTimeMillis());
            records.put(key, record); writes++; return record;
        }
        @Override public synchronized boolean delete(XrossDbKey key, long expected) { return records.remove(key) != null; }
        @Override public synchronized XrossDbPage scanPage(String ns, String collection, String after, int limit) {
            if (failScans) throw new IllegalStateException("unavailable");
            maxScanLimit = Math.max(maxScanLimit, limit);
            var candidates = records.values().stream()
                    .filter(r -> r.key().namespace().equals(ns) && r.key().collection().equals(collection))
                    .filter(r -> after == null || r.key().key().compareTo(after) > 0)
                    .sorted(Comparator.comparing(r -> r.key().key())).toList();
            var page = candidates.stream().limit(limit).toList();
            return new XrossDbPage(page, candidates.size() > limit ? page.get(page.size() - 1).key().key() : null);
        }
        @Override public XrossDbBatchResult applyBatch(List<XrossDbMutation> mutations) { throw new UnsupportedOperationException(); }
        @Override public void verifyConnection() { }
    }
}
