package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain;
import java.time.Duration;

/** Owns the old Engine's drain until the supervisor commits or aborts a handoff. */
final class SupervisorHandoffSession {
    private static final Duration DEADLINE = Duration.ofSeconds(30);
    interface Drain {
        void drain(Duration timeout) throws Exception;
        byte[] snapshot(Duration timeout) throws Exception;
        void resume(Duration timeout) throws Exception;
        void commitAndUnload() throws Exception;
        void releaseAfterGatewayShutdown() throws Exception;
    }
    interface Engine {
        Drain open() throws Exception;
        void stop() throws Exception;
    }
    private final Engine engine;
    private Drain drain;
    private long transfer;

    SupervisorHandoffSession(XrossEngine engine) {
        java.util.Objects.requireNonNull(engine);
        this.engine = new Engine() {
            public Drain open() throws Exception {
                var config = engine.getConfiguration();
                var gateway = new com.ztraqto.openxross.runtime.shard.DiscordGatewayBotInfoClient().fetch(config.discordToken());
                if (!gateway.canStartShardSet(config.shards().shardIds().size())) {
                    throw new IllegalStateException("Discord session start limit is insufficient for Supervisor reload");
                }
                SupervisorEngineDrain opened = engine.openSupervisorDrain();
                return new Drain() {
                    public void drain(Duration timeout) throws Exception { opened.drain(timeout); }
                    public byte[] snapshot(Duration timeout) throws Exception { return opened.snapshot(timeout); }
                    public void resume(Duration timeout) throws Exception { opened.resume(timeout); }
                    public void commitAndUnload() { opened.commitAndUnload(); }
                    public void releaseAfterGatewayShutdown() { opened.releaseAfterGatewayShutdown(); }
                };
            }
            public void stop() { engine.stop(); }
        };
    }

    SupervisorHandoffSession(Engine engine) {
        this.engine = java.util.Objects.requireNonNull(engine);
    }

    synchronized byte[] prepare(long id) throws Exception {
        if (id <= 0 || drain != null) throw new IllegalStateException("Invalid or concurrent Supervisor handoff");
        Drain opened;
        try {
            opened = engine.open();
        } catch (Exception failure) {
            if (failure.getSuppressed().length != 0) throw new UnsafeHandoffException(failure);
            throw failure;
        }
        drain = opened;
        transfer = id;
        try {
            opened.drain(DEADLINE);
            return opened.snapshot(DEADLINE);
        } catch (Exception failure) {
            try {
                opened.resume(DEADLINE);
                drain = null;
                transfer = 0;
            } catch (Exception resumeFailure) {
                failure.addSuppressed(resumeFailure);
                throw new UnsafeHandoffException(failure);
            }
            throw failure;
        }
    }

    synchronized void abort(long id) throws Exception {
        requireTransfer(id);
        try {
            drain.resume(DEADLINE);
            drain = null;
            transfer = 0;
        } catch (Exception failure) {
            throw new UnsafeHandoffException(failure);
        }
    }

    synchronized void commit(long id) throws Exception {
        requireTransfer(id);
        try {
            drain.commitAndUnload();
            engine.stop();
            drain.releaseAfterGatewayShutdown();
            drain = null;
            transfer = 0;
        } catch (Exception failure) {
            throw new UnsafeHandoffException(failure);
        }
    }

    private void requireTransfer(long id) {
        if (id <= 0 || drain == null || id != transfer) throw new IllegalStateException("Supervisor handoff identity does not match");
    }

    static final class UnsafeHandoffException extends Exception {
        UnsafeHandoffException(Throwable cause) { super("Supervisor handoff could not be safely resumed", cause); }
    }
}
