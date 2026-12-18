package com.ztraqto.openxross.runtime;

import net.dv8tion.jda.api.sharding.ShardManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class XrossBotRuntimeLiveShardTest {
    @Test
    void addsAndRemovesOnlyChangedShardWithoutRestartingManager() throws Exception {
        List<String> calls = new ArrayList<>();
        ShardManager manager = (ShardManager) Proxy.newProxyInstance(
                ShardManager.class.getClassLoader(), new Class<?>[]{ShardManager.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "start", "shutdown" -> {
                            // A no-argument call would affect the surviving shards as well.
                            calls.add(method.getName() + ":" + (args == null ? "ALL" : args[0]));
                            return null;
                        }
                        case "getShardById" -> { return null; }
                        default -> throw new AssertionError("Unexpected manager operation: " + method.getName());
                    }
                });
        XrossBotRuntime runtime = new XrossBotRuntime(null, null, null);
        var field = XrossBotRuntime.class.getDeclaredField("shardManager");
        field.setAccessible(true);
        field.set(runtime, manager);

        runtime.applyLiveShardOwnership(Set.of(1));
        runtime.applyLiveShardOwnership(Set.of(0, 1));
        runtime.applyLiveShardOwnership(Set.of(0, 1));
        runtime.applyLiveShardOwnership(Set.of(1));

        assertEquals(List.of("start:1", "start:0", "shutdown:0"), calls);
        assertSame(manager, runtime.getShardManager());
    }
}
