package com.ztraqto.openxross.service;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import com.ztraqto.openxross.api.rollout.RingRollout;
import com.ztraqto.openxross.api.rollout.RingRolloutDefinition;
import com.ztraqto.openxross.config.XrossShardConfiguration;
import com.ztraqto.openxross.core.rollout.RingRolloutEngine;
import net.dv8tion.jda.api.sharding.ShardManager;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ring Rollout handles by service id (OXE 1.9.0). Handles survive plugin reloads; a reloaded plugin
 * gets the same handle back when it defines an identical ring order.
 *
 * @since 1.9.0
 */
public final class RingRolloutService implements IService {
    private final XrossShardConfiguration shards;
    private final Map<String, RingRolloutEngine> handles = new ConcurrentHashMap<>();
    private volatile XrossEngine engine;

    public RingRolloutService(XrossShardConfiguration shards) {
        this.shards = shards;
    }

    @Override
    public void init(XrossEngine engine) {
        this.engine = engine;
    }

    @Override
    public void shutdown() {
        // Handles are in-memory and re-filled by their owners after restart.
    }

    @Override
    public String getName() {
        return "RingRolloutService";
    }

    /** Returns the handle for the definition's service; identical re-definitions are idempotent. */
    public synchronized RingRollout define(RingRolloutDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        RingRolloutEngine existing = handles.get(definition.service());
        if (existing != null) {
            if (!existing.definition().equals(definition)) {
                throw new IllegalStateException("Ring Rollout service " + definition.service() + " is already defined with different rings.");
            }
            return existing;
        }
        RingRolloutEngine created = new RingRolloutEngine(definition, this::totalShards, System::currentTimeMillis);
        handles.put(definition.service(), created);
        return created;
    }

    public Optional<RingRollout> find(String service) {
        return Optional.ofNullable(handles.get(service));
    }

    public Collection<RingRollout> all() {
        return List.copyOf(handles.values());
    }

    /** Live total shard count: the connected shard manager first, configuration otherwise. */
    public int totalShards() {
        XrossEngine current = engine;
        ShardManager manager = current == null ? null : current.getShardManager();
        if (manager != null && manager.getShardsTotal() > 0) return manager.getShardsTotal();
        return shards == null ? 1 : Math.max(1, shards.totalShards());
    }
}
