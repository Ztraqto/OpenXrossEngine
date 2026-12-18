package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.console.XrossConsoleScope;
import com.ztraqto.openxross.api.database.XrossDbBatchResult;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbMutation;
import com.ztraqto.openxross.api.database.XrossDbPage;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.ApplicationInfo;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.sharding.ShardManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XrossConsoleServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final XrossDbKey SETTINGS_KEY = new XrossDbKey("xross-console", "settings", "primary");

    @Test
    void waitsForManagedShardsBeforeLoadingApplicationOwnerAndThenAuthorizesIt() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(0L, clock)) {
            FakeGateway gateway = new FakeGateway();
            fixture.service.attach(gateway.shardManager(), null);

            fixture.service.maintainConnection();
            assertTrue(gateway.applicationActions.isEmpty(), "no owner lookup should be requested without a shard");

            gateway.shards.set(List.of(jda()));
            fixture.service.maintainConnection();
            assertEquals(1, gateway.applicationActions.size());

            long ownerId = 123456789012345678L;
            gateway.applicationActions.get(0).succeed(applicationInfo(ownerId));

            assertTrue(fixture.service.isAdministrator(ownerId));
            fixture.service.maintainConnection();
            assertEquals(1, gateway.applicationActions.size(), "a successful owner lookup should be cached");
        }
    }

    @Test
    void retriesApplicationOwnerLookupOnlyAfterThirtySecondBackoff() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(0L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            fixture.service.attach(gateway.shardManager(), null);

            fixture.service.maintainConnection();
            assertEquals(1, gateway.applicationActions.size());
            gateway.applicationActions.get(0).fail(new IllegalStateException("temporary failure"));

            fixture.service.maintainConnection();
            clock.advance(29_999L);
            fixture.service.maintainConnection();
            assertEquals(1, gateway.applicationActions.size(), "retry must wait for the backoff deadline");

            clock.advance(1L);
            fixture.service.maintainConnection();
            assertEquals(2, gateway.applicationActions.size());
        }
    }

    @Test
    void sendsOneStartupNoticeWhenTheConfiguredChannelAppearsInCache() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(777L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            FakeChannel channel = new FakeChannel();
            fixture.service.attach(gateway.shardManager(), null);

            fixture.service.maintainConnection();
            assertTrue(channel.messageTexts.isEmpty(), "an uncached channel must leave the notice pending");

            gateway.cachedChannel.set(channel.channel());
            fixture.service.maintainConnection();
            assertEquals(1, channel.messageTexts.size());
            assertTrue(channel.messageTexts.get(0).contains("コンソールに接続しました"));
            assertEquals(1, channel.actions.size());

            fixture.service.maintainConnection();
            assertEquals(1, channel.messageTexts.size(), "an in-flight notice must not be duplicated");
            channel.actions.get(0).succeed(null);
            fixture.service.maintainConnection();
            assertEquals(1, channel.messageTexts.size(), "a delivered notice must not be sent again");
        }
    }

    @Test
    void retriesFailedStartupNoticeOnlyAfterThirtySecondBackoff() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(777L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            FakeChannel channel = new FakeChannel();
            gateway.cachedChannel.set(channel.channel());
            fixture.service.attach(gateway.shardManager(), null);

            fixture.service.maintainConnection();
            assertEquals(1, channel.actions.size());
            channel.actions.get(0).fail(new IllegalStateException("temporary failure"));

            fixture.service.maintainConnection();
            clock.advance(29_999L);
            fixture.service.maintainConnection();
            assertEquals(1, channel.actions.size(), "failed notice must not retry before the deadline");

            clock.advance(1L);
            fixture.service.maintainConnection();
            assertEquals(2, channel.actions.size());
            channel.actions.get(1).succeed(null);
            fixture.service.maintainConnection();
            assertEquals(2, channel.actions.size());
        }
    }

    @Test
    void zeroChannelDisablesStartupNotices() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(0L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            FakeChannel channel = new FakeChannel();
            gateway.cachedChannel.set(channel.channel());
            fixture.service.attach(gateway.shardManager(), null);

            fixture.service.maintainConnection();

            assertTrue(channel.messageTexts.isEmpty());
            assertTrue(channel.actions.isEmpty());
        }
    }

    @Test
    void bindAndUnbindCancelAStartupNoticeWaitingForTheOldChannel() {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(777L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            fixture.service.attach(gateway.shardManager(), null);
            fixture.service.maintainConnection();

            fixture.service.bind(888L, XrossConsoleScope.LIFECYCLE_ONLY);
            FakeChannel channelAfterBind = new FakeChannel();
            gateway.cachedChannel.set(channelAfterBind.channel());
            fixture.service.maintainConnection();
            assertTrue(channelAfterBind.messageTexts.isEmpty(), "bind must cancel the old startup notice");

            gateway.cachedChannel.set(null);
            fixture.service.unbind();
            FakeChannel channelAfterUnbind = new FakeChannel();
            gateway.cachedChannel.set(channelAfterUnbind.channel());
            fixture.service.maintainConnection();
            assertTrue(channelAfterUnbind.messageTexts.isEmpty(), "unbind must leave no pending startup notice");
        }
    }

    @Test
    void callbackFromDetachedAttachmentCannotLoadAdministrators() throws Exception {
        FakeClock clock = new FakeClock();
        try (Fixture fixture = new Fixture(0L, clock)) {
            FakeGateway gateway = new FakeGateway();
            gateway.shards.set(List.of(jda()));
            fixture.service.attach(gateway.shardManager(), null);
            fixture.service.maintainConnection();
            assertEquals(1, gateway.applicationActions.size());

            fixture.service.detach();
            long staleOwnerId = 123456789012345678L;
            gateway.applicationActions.get(0).succeed(applicationInfo(staleOwnerId));

            assertFalse(applicationAdministrators(fixture.service).contains(staleOwnerId));
        }
    }

    private static ApplicationInfo applicationInfo(long ownerId) {
        User owner = proxy(User.class, (ignored, method, args) -> switch (method.getName()) {
            case "getIdLong" -> ownerId;
            case "getId" -> Long.toString(ownerId);
            default -> defaultValue(method.getReturnType());
        });
        return proxy(ApplicationInfo.class, (ignored, method, args) -> switch (method.getName()) {
            case "getOwner" -> owner;
            case "getTeam" -> null;
            default -> defaultValue(method.getReturnType());
        });
    }

    private static JDA jda() {
        return proxy(JDA.class, (ignored, method, args) -> defaultValue(method.getReturnType()));
    }

    @SuppressWarnings("unchecked")
    private static Set<Long> applicationAdministrators(XrossConsoleService service) throws Exception {
        Field field = XrossConsoleService.class.getDeclaredField("applicationAdministratorIds");
        field.setAccessible(true);
        return (Set<Long>) field.get(service);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return '\0';
        return null;
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static final class FakeClock implements LongSupplier {
        private final AtomicLong millis = new AtomicLong(1_000L);

        @Override
        public long getAsLong() {
            return millis.get();
        }

        private void advance(long elapsedMillis) {
            millis.addAndGet(elapsedMillis);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final MemoryDb database = new MemoryDb();
        private final XrossConsoleService service;

        private Fixture(long channelId, FakeClock clock) {
            database.seed(channelId);
            service = new XrossConsoleService(database, clock);
            service.init(null);
        }

        @Override
        public void close() {
            service.detach();
        }
    }

    private static final class MemoryDb implements XrossDbClient {
        private final Map<XrossDbKey, XrossDbRecord> records = new java.util.concurrent.ConcurrentHashMap<>();

        private void seed(long channelId) {
            JsonNode payload = JSON.valueToTree(new XrossConsoleService.ConsoleSettings(
                    channelId, XrossConsoleScope.LIFECYCLE_ONLY));
            records.put(SETTINGS_KEY, new XrossDbRecord(SETTINGS_KEY, payload, 1L, 1L));
        }

        @Override
        public Optional<XrossDbRecord> read(XrossDbKey key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public XrossDbRecord write(XrossDbKey key, JsonNode payload, long expectedRevision) {
            XrossDbRecord record = new XrossDbRecord(key, payload, expectedRevision + 1L, 1L);
            records.put(key, record);
            return record;
        }

        @Override
        public boolean delete(XrossDbKey key, long expectedRevision) {
            return records.remove(key) != null;
        }

        @Override
        public XrossDbPage scanPage(String namespace, String collection, String afterKey, int limit) {
            return new XrossDbPage(List.of(), null);
        }

        @Override
        public XrossDbBatchResult applyBatch(List<XrossDbMutation> mutations) {
            return new XrossDbBatchResult(List.of(), List.of());
        }

        @Override
        public void verifyConnection() { }
    }

    private static final class FakeGateway {
        private final AtomicReference<List<JDA>> shards = new AtomicReference<>(List.of());
        private final AtomicReference<TextChannel> cachedChannel = new AtomicReference<>();
        private final List<FakeAsyncAction> applicationActions = new CopyOnWriteArrayList<>();
        private ShardManager shardManager() {
            return proxy(ShardManager.class, (ignored, method, args) -> switch (method.getName()) {
                case "getShards" -> shards.get();
                case "retrieveApplicationInfo" -> {
                    FakeAsyncAction action = new FakeAsyncAction();
                    applicationActions.add(action);
                    yield action.as(RestAction.class);
                }
                case "getTextChannelById" -> cachedChannel.get();
                default -> defaultValue(method.getReturnType());
            });
        }
    }

    private static final class FakeChannel {
        private final List<String> messageTexts = new CopyOnWriteArrayList<>();
        private final List<FakeAsyncAction> actions = new CopyOnWriteArrayList<>();

        private TextChannel channel() {
            return proxy(TextChannel.class, (ignored, method, args) -> {
                if (method.getName().equals("sendMessage")) {
                    messageTexts.add(String.valueOf(args[0]));
                    FakeAsyncAction action = new FakeAsyncAction();
                    actions.add(action);
                    return action.as(MessageCreateAction.class);
                }
                return defaultValue(method.getReturnType());
            });
        }
    }

    private static final class FakeAsyncAction {
        private int queueCalls;
        private Consumer<Object> success;
        private Consumer<Throwable> failure;

        @SuppressWarnings("unchecked")
        private <T> T as(Class<T> actionType) {
            Object[] action = new Object[1];
            action[0] = Proxy.newProxyInstance(actionType.getClassLoader(), new Class<?>[]{actionType},
                    (ignored, method, args) -> {
                        if (method.getName().equals("queue")) {
                            queueCalls++;
                            if (args != null && args.length > 0 && args[0] instanceof Consumer<?> callback) {
                                success = (Consumer<Object>) callback;
                            }
                            if (args != null && args.length > 1 && args[1] instanceof Consumer<?> callback) {
                                failure = (Consumer<Throwable>) callback;
                            }
                            return null;
                        }
                        return method.getReturnType().isInstance(action[0])
                                ? action[0]
                                : defaultValue(method.getReturnType());
                    });
            return (T) action[0];
        }

        private void succeed(Object value) {
            if (success != null) success.accept(value);
        }

        private void fail(Throwable error) {
            if (failure != null) failure.accept(error);
        }
    }
}
