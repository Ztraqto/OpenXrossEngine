package com.ztraqto.openxross.core.rollout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.rollout.RingRollout;
import com.ztraqto.openxross.api.rollout.RingRolloutDefinition;
import com.ztraqto.openxross.api.rollout.RolloutApplyResult;
import com.ztraqto.openxross.api.rollout.RolloutContext;
import com.ztraqto.openxross.api.rollout.RolloutFeature;
import com.ztraqto.openxross.api.rollout.RolloutSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Pure Ring Rollout core: validation, revision handling and resolution. No JDA dependency. */
public final class RingRolloutEngine implements RingRollout {
    private static final Logger LOG = LoggerFactory.getLogger(RingRolloutEngine.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RingRolloutDefinition definition;
    private final IntSupplier runtimeTotalShards;
    private final LongSupplier clock;
    private final Map<String, RolloutFeature> features = new ConcurrentHashMap<>();
    private final List<Consumer<RolloutSnapshot>> listeners = new CopyOnWriteArrayList<>();
    private volatile State state = new State(null, 0L, "");

    private record State(RolloutPolicy policy, long confirmedAt, String json) {
    }

    public RingRolloutEngine(RingRolloutDefinition definition, IntSupplier runtimeTotalShards, LongSupplier clock) {
        this.definition = Objects.requireNonNull(definition, "definition");
        this.runtimeTotalShards = Objects.requireNonNull(runtimeTotalShards, "runtimeTotalShards");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public RingRolloutDefinition definition() {
        return definition;
    }

    @Override
    public String service() {
        return definition.service();
    }

    @Override
    public List<String> rings() {
        return definition.rings();
    }

    @Override
    public String defaultRing() {
        return definition.defaultRing();
    }

    @Override
    public int ringIndex(String ring) {
        return definition.indexOf(ring);
    }

    @Override
    public synchronized void registerFeature(RolloutFeature feature) {
        Objects.requireNonNull(feature, "feature");
        if (feature.defaultRollout() != null && definition.indexOf(feature.defaultRollout()) < 0) {
            throw new IllegalArgumentException("Unknown default rollout ring " + feature.defaultRollout() + " for " + feature.id() + ".");
        }
        RolloutFeature existing = features.putIfAbsent(feature.id(), feature);
        if (existing != null && !existing.equals(feature)) {
            throw new IllegalStateException("Feature " + feature.id() + " is already registered differently.");
        }
        RolloutPolicy active = state.policy;
        if (existing == null && active != null) {
            try {
                RolloutPolicy.parse(active.document(), definition, features.keySet());
            } catch (RolloutPolicy.InvalidPolicyException invalid) {
                features.remove(feature.id());
                throw new IllegalStateException("Active policy has invalid values for " + feature.id() + ": " + invalid.getMessage());
            }
        }
    }

    @Override
    public synchronized RolloutApplyResult apply(JsonNode document) {
        State current = state;
        long currentRevision = current.policy == null ? -1L : current.policy.revision();
        RolloutPolicy parsed;
        String json;
        try {
            json = document == null ? "" : MAPPER.writeValueAsString(document);
            if (json.getBytes(StandardCharsets.UTF_8).length > RolloutPolicy.MAX_BYTES) {
                throw new RolloutPolicy.InvalidPolicyException("Policy is larger than " + RolloutPolicy.MAX_BYTES + " bytes.");
            }
            parsed = RolloutPolicy.parse(document, definition, features.keySet());
        } catch (RolloutPolicy.InvalidPolicyException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            LOG.warn("Ring Rollout policy for {} rejected: {}", definition.service(), invalid.getMessage());
            return new RolloutApplyResult(RolloutApplyResult.Status.REJECTED, currentRevision, invalid.getMessage());
        }
        long now = clock.getAsLong();
        if (current.policy != null && parsed.revision() == currentRevision) {
            if (!current.policy.document().equals(parsed.document())) {
                LOG.warn("Ring Rollout policy for {} rejected: revision {} was reused with different content.",
                        definition.service(), parsed.revision());
                return new RolloutApplyResult(RolloutApplyResult.Status.REJECTED, currentRevision, "Revision reused with different content.");
            }
            state = new State(current.policy, now, current.json);
            return new RolloutApplyResult(RolloutApplyResult.Status.CONFIRMED, currentRevision, "Confirmed.");
        }
        if (parsed.revision() < currentRevision) {
            LOG.warn("Ring Rollout policy for {} rejected: revision {} is older than active revision {}.",
                    definition.service(), parsed.revision(), currentRevision);
            return new RolloutApplyResult(RolloutApplyResult.Status.REJECTED, currentRevision, "Older revision.");
        }
        state = new State(parsed, now, json);
        LOG.info("Ring Rollout policy for {} revision {} applied ({} Guild rules, {} Shard rules, {} features).",
                definition.service(), parsed.revision(), parsed.guildRings().size(), parsed.shardRings().size(), parsed.features().size());
        RolloutSnapshot snapshot = snapshot();
        for (Consumer<RolloutSnapshot> listener : listeners) {
            try {
                listener.accept(snapshot);
            } catch (RuntimeException failure) {
                LOG.warn("Ring Rollout listener failed for {}.", definition.service(), failure);
            }
        }
        return new RolloutApplyResult(RolloutApplyResult.Status.APPLIED, parsed.revision(), "Applied.");
    }

    @Override
    public String ring(RolloutContext context) {
        return resolveRing(state.policy, normalize(context));
    }

    @Override
    public String value(String feature, RolloutContext context) {
        Objects.requireNonNull(feature, "feature");
        RolloutPolicy policy = state.policy;
        RolloutFeature registered = features.get(feature);
        if (policy == null) return registered == null ? RolloutFeature.OFF : registered.safeValue();
        Resolved ctx = normalize(context);
        String ring = resolveRing(policy, ctx);
        RolloutPolicy.Entry entry = policy.features().get(feature);
        if (entry != null) {
            if (ctx.guildKey != null) {
                String guild = entry.guilds().get(ctx.guildKey);
                if (guild != null) return guild;
            }
            if (ctx.shard != null && shardRulesApply(policy)) {
                String shard = entry.shards().get(ctx.shard);
                if (shard != null) return shard;
            }
            String byRing = entry.rings().get(ring);
            if (byRing != null) return byRing;
            if (entry.rollout() != null) return throughRing(ring, entry.rollout());
            if (entry.defaultValue() != null) return entry.defaultValue();
        }
        if (registered == null) return RolloutFeature.OFF;
        return registered.defaultRollout() != null ? throughRing(ring, registered.defaultRollout()) : registered.safeValue();
    }

    @Override
    public RolloutSnapshot snapshot() {
        State current = state;
        return new RolloutSnapshot(definition.service(), current.policy != null,
                current.policy == null ? -1L : current.policy.revision(), current.confirmedAt, current.json);
    }

    @Override
    public boolean isStale(Duration maxAge) {
        State current = state;
        return current.policy == null || clock.getAsLong() - current.confirmedAt > maxAge.toMillis();
    }

    @Override
    public void addListener(Consumer<RolloutSnapshot> listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** Discord's shard formula over the unsigned snowflake. */
    public static int shardForGuild(long guildId, int totalShards) {
        if (totalShards < 1) throw new IllegalArgumentException("totalShards must be positive.");
        return (int) Long.remainderUnsigned(guildId >>> 22, totalShards);
    }

    private String throughRing(String ring, String rollout) {
        int index = definition.indexOf(ring);
        int limit = definition.indexOf(rollout);
        return index >= 0 && limit >= 0 && index <= limit ? RolloutFeature.ON : RolloutFeature.OFF;
    }

    private String resolveRing(RolloutPolicy policy, Resolved ctx) {
        if (policy == null) return definition.defaultRing();
        if (ctx.guildKey != null) {
            String guild = policy.guildRings().get(ctx.guildKey);
            if (guild != null) return guild;
        }
        if (ctx.shard != null && shardRulesApply(policy)) {
            String shard = policy.shardRings().get(ctx.shard);
            if (shard != null) return shard;
        }
        return policy.defaultRing();
    }

    private boolean shardRulesApply(RolloutPolicy policy) {
        return policy.totalShards() == runtimeTotalShards.getAsInt();
    }

    private record Resolved(String guildKey, Integer shard) {
    }

    private Resolved normalize(RolloutContext context) {
        if (context == null) return new Resolved(null, null);
        String guildKey = context.guildId() == null ? null : Long.toUnsignedString(context.guildId());
        Integer shard = context.shardId();
        if (shard == null && context.guildId() != null) {
            int total = runtimeTotalShards.getAsInt();
            if (total >= 1) shard = shardForGuild(context.guildId(), total);
        }
        return new Resolved(guildKey, shard);
    }
}
