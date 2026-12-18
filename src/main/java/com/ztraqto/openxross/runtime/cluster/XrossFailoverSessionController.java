package com.ztraqto.openxross.runtime.cluster;

import net.dv8tion.jda.api.utils.SessionController;
import net.dv8tion.jda.api.utils.SessionControllerAdapter;
import java.util.concurrent.ConcurrentHashMap;

/** Rechecks ownership at actual queue execution, including reconnects after fencing. */
public final class XrossFailoverSessionController extends SessionControllerAdapter {
    private final XrossShardFailover leases;
    private final ConcurrentHashMap<SessionConnectNode, SessionConnectNode> wrappers = new ConcurrentHashMap<>();
    public XrossFailoverSessionController(XrossShardFailover leases) { this.leases = leases; }
    @Override public void appendSession(SessionConnectNode node) {
        super.appendSession(wrap(node));
    }
    SessionConnectNode wrap(SessionConnectNode node) {
        long epoch = leases.sessionEpoch(node.getShardInfo().getShardId());
        var wrapped = new SessionConnectNode() {
            public boolean isReconnect() { return node.isReconnect(); }
            public net.dv8tion.jda.api.JDA getJDA() { return node.getJDA(); }
            public net.dv8tion.jda.api.JDA.ShardInfo getShardInfo() { return node.getShardInfo(); }
            public void run(boolean reconnect) throws InterruptedException {
                int shard = getShardInfo().getShardId();
                try {
                    while (leases.permits(shard, epoch)) {
                        boolean allowed = reconnect;
                        try { allowed = allowed || leases.reserveIdentify(shard); }
                        catch (RuntimeException unavailable) { /* no connection without coordination */ }
                        if (allowed && leases.permits(shard, epoch)) { node.run(reconnect); return; }
                        Thread.sleep(500);
                    }
                    getJDA().shutdownNow();
                } finally { wrappers.remove(node, this); }
            }
        };
        wrappers.put(node, wrapped);
        return wrapped;
    }
    @Override public void removeSession(SessionConnectNode node) {
        var wrapped = wrappers.remove(node);
        super.removeSession(wrapped == null ? node : wrapped);
    }
}
