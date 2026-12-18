# Shard failover (1.9.2)

```json
{
  "cluster": {
    "mode": "static",
    "clusterId": "example-bot",
    "nodeId": "node-b",
    "shardFailover": true,
    "failoverEligible": true,
    "maxShardsPerNode": 2,
    "failoverReserveMiB": 256,
    "heartbeatSeconds": 10,
    "nodeTimeoutSeconds": 45,
    "coordinationLossTimeoutSeconds": 25
  },
  "shards": { "mode": "fixed", "totalShards": 2, "shardIds": [1] }
}
```

Node-b connects only leased shards. If node-a's Shard 0 lease expires, eligible node-b can claim it and call `ShardManager.start(0)` while Shard 1 stays connected. Explicit per-node capacity and JVM heap headroom guard new takeovers; memory headroom cannot predict every Guild's load, so operators must size the cap appropriately. Do not enable takeover on an undersized machine.

Leases live in namespace `xross-cluster`, collection `<clusterId>--static-shard-leases`, key `<applicationId>:<totalShards>:<shardId>`. Layout key is `<applicationId>:layout`; protocol is 2. Claims contain Bot application ID, total, shard ID, node ID, process instance ID and expiry. A recovered process waits when another process still holds a live claim. Assignment remains sticky rather than forcing a return migration.

The default owner lease lasts 45 seconds. Local monotonic ownership expires 20 seconds earlier; another host only claims after the shared expiry. DB outages, prolonged reconnect/startup failure and ownership conflicts fence local sessions. Already-fenced IDs stay quarantined until that process restarts, so a delayed JDA queue item cannot reopen an old session. A surviving authorized node can take them over. No eligible capacity leaves that shard unavailable and does not interrupt healthy shards.

The shared IDENTIFY gate serializes new sessions at six-second intervals. Discord session-start limits and Gateway connection/READY time still apply. Keep participating host clocks synchronized within the heartbeat margin and provide an external fence for hosts that can pause execution indefinitely.

Standalone operation needs only engine configuration and a shared XrossDbClient. No controller is required. An optional `cluster.failoverPolicyFile` accepts a private JSON `{ "enabled": true, "maxShards": 2, "expiresAt": 1791345600000 }`. Policy expiry must be within 60 seconds; missing, invalid or stale policy disables new takeovers while existing leases continue. Disabling eligibility or lowering a ceiling does not evict already-running shards. The file is an optional adapter boundary, not a ZCC protocol. An optional `cluster.runtimeStatusFile` publishes local PID, timestamp, total, owned IDs and READY IDs for supervisors.

Global leadership, application-specific PRIMARY duties, external authentication and the operator UI belong to applications. Application plugins can use ShardService to address newly connected Guilds; same-process listeners/providers persist for added shards. Abrupt lease-loss stopping callbacks are asynchronous after immediate disconnection so plugin I/O cannot delay fencing.
