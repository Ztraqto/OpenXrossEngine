# ChannelUtil (2.0 development)

Plugins can send a message to a guild's Discord system channel or a uniquely named text or announcement channel without knowing its channel ID:

```java
import com.ztraqto.openxross.api.channel.ChannelUtil;

getChannelUtil().send(ChannelUtil.Target.systemChannel(), "Announcement")
    .thenAccept(deliveries -> deliveries.forEach(delivery -> {
        if (!delivery.succeeded()) getLogger().warn("Guild {}: {}", delivery.guildId(), delivery.error());
    }))
    .exceptionally(error -> { getLogger().error("Broadcast failed or its outcome is unknown", error); return null; });
getChannelUtil().send(ChannelUtil.Target.named("announcements").inGuild(guildId), "Hello");
```

`send` returns an asynchronous result for each destination guild. Missing channels, duplicate names and Discord delivery failures are individual results. Names are case-sensitive; a disabled system channel is reported as missing. Messages contain 1–2,000 UTF-16 code units and mentions are disabled.

For AUTO/STATIC clusters or partial shard configurations, each node registers its currently connected shards in the shared XrossDB/SoraneDB. All nodes must run a compatible ChannelRelay and use the same database, cluster ID and Bot identity. Partial-shard configurations with clustering disabled must still use a shared remote database and matching cluster ID. All shard owners must be visible with no overlap before an all-guild broadcast starts. A single-guild request needs its shard owner to be visible and is routed to that owner, even when another shard is unavailable. Nodes periodically renew their registrations, so clocks need to be synchronized. A node without the relay, including a Sorane Engine node, leaves its shards unavailable for this broadcast protocol and causes requests to fail rather than silently omit those guilds.

Requests and results are temporarily stored in the shared DB. Relay nodes remove expired records after the 15-minute request deadline plus a 5-minute cleanup delay; if no node is running then, cleanup occurs when a node next runs. A node claims each request once. If a node dies, connectivity fails, or ownership changes after sending starts, the future can complete exceptionally or time out with an unknown outcome: some messages may already have arrived. Do not retry automatically if duplicates would be harmful. Discord delivery and database state cannot be committed atomically. The relay tests cover fake Discord delivery and authenticated loopback HTTP DB; live Discord, real multi-machine networks, network partitions and mixed-engine delivery have not been verified.

# SoraneDB and Quicluster

Sorane 1.2.0 implements the XrossDB HTTP protocol and shared AUTO cluster and Quicluster records. Configure OXE's remote database URL and token for the SoraneDB server; for enrollment use `--mode=bot --quicluster` and approve the matching request in the existing cluster's Console. See [Quicluster](QUICLUSTER.md). Use the same bot token and shared database, unique node IDs, and compatible command/plugin definitions on all nodes. Database credentials grant access to the entire database. Sorane's `docs/OXE_MIXED_CLUSTER.md` describes mixed-cluster limitations. The development copy passed the local SoraneDB and Quicluster interoperability tests; see [verification](SORANE_INTEROP_2.0.md) for coverage and limitations.
