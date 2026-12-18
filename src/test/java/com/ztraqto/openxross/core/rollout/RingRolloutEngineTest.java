package com.ztraqto.openxross.core.rollout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.api.rollout.RingRolloutDefinition;
import com.ztraqto.openxross.api.rollout.RolloutApplyResult;
import com.ztraqto.openxross.api.rollout.RolloutContext;
import com.ztraqto.openxross.api.rollout.RolloutFeature;
import com.ztraqto.openxross.api.rollout.RolloutSnapshot;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shared vectors with the Ads Worker TypeScript implementation (Shared/ring-rollout/vectors.json). */
class RingRolloutEngineTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode vectors() throws Exception {
        try (InputStream in = RingRolloutEngineTest.class.getResourceAsStream("/ringrollout/vectors.json")) {
            return MAPPER.readTree(in);
        }
    }

    private static RingRolloutEngine engine(JsonNode vectors, int totalShards, AtomicLong clock) {
        JsonNode def = vectors.get("definition");
        List<String> rings = new ArrayList<>();
        def.get("rings").forEach(ring -> rings.add(ring.textValue()));
        RingRolloutEngine engine = new RingRolloutEngine(
                new RingRolloutDefinition(def.get("service").textValue(), rings, def.get("defaultRing").textValue()),
                () -> totalShards, clock::get);
        for (JsonNode feature : def.get("features")) {
            JsonNode rollout = feature.get("defaultRollout");
            engine.registerFeature(new RolloutFeature(feature.get("id").textValue(), feature.get("safe").textValue(),
                    rollout == null || rollout.isNull() ? null : rollout.textValue()));
        }
        return engine;
    }

    private static RolloutContext context(JsonNode guildId) {
        return guildId == null || guildId.isNull() ? RolloutContext.global() : RolloutContext.guild(Long.parseLong(guildId.textValue()));
    }

    @TestFactory
    List<DynamicTest> resolutionVectors() throws Exception {
        JsonNode vectors = vectors();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode group : vectors.get("resolution")) {
            tests.add(DynamicTest.dynamicTest(group.get("name").textValue(), () -> {
                RingRolloutEngine engine = engine(vectors, group.get("totalShards").intValue(), new AtomicLong(1_000));
                if (!group.get("policy").isNull()) {
                    assertEquals(RolloutApplyResult.Status.APPLIED, engine.apply(group.get("policy")).status());
                }
                for (JsonNode c : group.get("cases")) {
                    RolloutContext ctx = context(c.get("guildId"));
                    assertEquals(c.get("ring").textValue(), engine.ring(ctx), "ring for " + c.get("guildId"));
                    for (Map.Entry<String, JsonNode> value : c.get("values").properties()) {
                        assertEquals(value.getValue().textValue(), engine.value(value.getKey(), ctx),
                                value.getKey() + " for " + c.get("guildId"));
                    }
                }
            }));
        }
        return tests;
    }

    @TestFactory
    List<DynamicTest> invalidVectors() throws Exception {
        JsonNode vectors = vectors();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode invalid : vectors.get("invalid")) {
            tests.add(DynamicTest.dynamicTest(invalid.get("name").textValue(), () -> {
                RingRolloutEngine engine = engine(vectors, 4, new AtomicLong(1_000));
                RolloutApplyResult result = engine.apply(invalid.get("policy"));
                assertEquals(RolloutApplyResult.Status.REJECTED, result.status(), result.message());
                assertFalse(engine.snapshot().loaded());
            }));
        }
        return tests;
    }

    @TestFactory
    List<DynamicTest> revisionVectors() throws Exception {
        JsonNode vectors = vectors();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode sequence : vectors.get("revisions")) {
            tests.add(DynamicTest.dynamicTest(sequence.get("name").textValue(), () -> {
                RingRolloutEngine engine = engine(vectors, 4, new AtomicLong(1_000));
                for (JsonNode step : sequence.get("steps")) {
                    assertEquals(step.get("expect").textValue(), engine.apply(step.get("policy")).status().name());
                }
            }));
        }
        return tests;
    }

    @Test
    void stalenessFollowsConfirmations() throws Exception {
        JsonNode vectors = vectors();
        AtomicLong clock = new AtomicLong(10_000);
        RingRolloutEngine engine = engine(vectors, 4, clock);
        assertTrue(engine.isStale(Duration.ofSeconds(300)));
        JsonNode policy = vectors.get("revisions").get(0).get("steps").get(0).get("policy");
        engine.apply(policy);
        assertFalse(engine.isStale(Duration.ofSeconds(300)));
        clock.addAndGet(301_000);
        assertTrue(engine.isStale(Duration.ofSeconds(300)));
        assertEquals(RolloutApplyResult.Status.CONFIRMED, engine.apply(policy).status());
        assertFalse(engine.isStale(Duration.ofSeconds(300)));
    }

    @Test
    void listenersSeeAppliedRevisionsOnly() throws Exception {
        JsonNode vectors = vectors();
        RingRolloutEngine engine = engine(vectors, 4, new AtomicLong(1));
        List<RolloutSnapshot> seen = new ArrayList<>();
        engine.addListener(seen::add);
        engine.addListener(snapshot -> { throw new IllegalStateException("listener failure is isolated"); });
        JsonNode policy = vectors.get("revisions").get(0).get("steps").get(0).get("policy");
        engine.apply(policy);
        engine.apply(policy);
        assertEquals(1, seen.size());
        assertEquals(2L, seen.get(0).revision());
    }

    @Test
    void featureRegistrationIsIdempotentAndChecksActivePolicy() throws Exception {
        JsonNode vectors = vectors();
        RingRolloutEngine engine = engine(vectors, 4, new AtomicLong(1));
        engine.registerFeature(new RolloutFeature("ads.delivery", "off", "Beta"));
        assertThrows(IllegalStateException.class, () -> engine.registerFeature(new RolloutFeature("ads.delivery", "off", null)));
        assertThrows(IllegalArgumentException.class, () -> engine.registerFeature(new RolloutFeature("x.y", "off", "GA")));
        ObjectNode policy = (ObjectNode) vectors.get("resolution").get(1).get("policy").deepCopy();
        assertTrue(engine.apply(policy).accepted());
        // x.web_only carries a non on/off value: registering it afterwards must be refused.
        assertThrows(IllegalStateException.class, () -> engine.registerFeature(RolloutFeature.off("x.web_only")));
        assertEquals("anything-goes", engine.value("x.web_only", RolloutContext.global()));
    }

    @Test
    void shardFormulaMatchesDiscord() {
        assertEquals(0, RingRolloutEngine.shardForGuild(123456789012345678L, 4));
        assertEquals(2, RingRolloutEngine.shardForGuild(223456789012345679L, 4));
        assertEquals(0, RingRolloutEngine.shardForGuild(223456789012345679L, 1));
    }

    @Test
    void explicitShardContextWithoutGuild() throws Exception {
        JsonNode vectors = vectors();
        AtomicInteger total = new AtomicInteger(4);
        RingRolloutEngine engine = new RingRolloutEngine(
                new RingRolloutDefinition("example-service", List.of("Private", "Experimental", "Preview", "Beta", "Master_Release"), "Master_Release"),
                total::get, () -> 1L);
        engine.apply(vectors.get("resolution").get(1).get("policy"));
        assertEquals("Beta", engine.ring(RolloutContext.shard(3)));
        total.set(8);
        assertEquals("Master_Release", engine.ring(RolloutContext.shard(3)));
    }

    @Test
    void oversizedPolicyIsRejected() throws Exception {
        JsonNode vectors = vectors();
        RingRolloutEngine engine = engine(vectors, 4, new AtomicLong(1));
        ObjectNode policy = (ObjectNode) vectors.get("revisions").get(0).get("steps").get(0).get("policy").deepCopy();
        ObjectNode guilds = policy.putObject("guildRings");
        ObjectNode overrides = policy.putObject("features").putObject("ads.delivery").putObject("guilds");
        for (int i = 0; i < 4_999; i++) {
            String guild = String.valueOf(100000000000000000L + i) + "00";
            guilds.put(guild, "Experimental");
            overrides.put(guild, "off");
        }
        assertTrue(MAPPER.writeValueAsString(policy).length() > RolloutPolicy.MAX_BYTES);
        assertEquals(RolloutApplyResult.Status.REJECTED, engine.apply(policy).status());
    }
}
