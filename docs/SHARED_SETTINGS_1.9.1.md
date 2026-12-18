# Shared settings in OpenXrossEngine 1.9.1

All nodes of one Bot must use the same logical XrossDB and setting definitions.
With the Cloudflare D1 Layer, connect every node to the same D1 gateway/database.
The provider stores data; the Engine owns caches, listeners and Discord presence.
Updating the D1 Layer alone cannot refresh an Engine service's in-memory state.

`SharedSettingsSyncService` runs automatically on every Bot node, including
static SHARD nodes, independently of cluster leadership. It starts after service
initialization, polls with a 30-second fixed delay, and shuts down before the
settings services. No public node-to-node port or Queue is needed.

| Setting | Propagation |
| --- | --- |
| Bot status template (`xross-core/settings/bot-status`) | Re-read every pass; applied to every shard in that node's ShardManager |
| Guild/user setting values | Shared reads remain current; paged background reconciliation also invokes existing registered listeners |
| Certification programs and profiles | Read directly from shared DB on use (existing behavior) |
| Pause and Bot BAN | Existing refresh-on-use behavior, with a two-second freshness interval |
| Voice master volume | Existing five-second DB poll |
| Startup config, administrators, node IDs, shard assignments, EEOB secrets | Node-local startup configuration; outside the Editor value synchronization |
| Ring Rollout | Existing explicit policy application API; this patch does not invent a shared policy transport |

Local Editor apply remains immediate. Other nodes converge automatically rather
than receiving a synchronous broadcast. Bot status normally converges on the
next pass (30 seconds plus operation time). Guild/user namespaces process one
page of at most 100 records each per pass, so large collections require several
passes for a sweep. Every page is visited; no first-page cutoff. Settings changes
are reconciled to the latest state, not replayed as a history of intermediate
values. Registered setting listeners must therefore be idempotent configuration
consumers, not one-off financial/event handlers.

A scope without registered listeners needs no background scan: its values are
already read from the shared DB on use. Observer snapshots retain only fields
with registered listeners, rather than every setting/secret in each record.

At first discovery, persisted values that differ from defaults notify listeners.
Unchanged effective values are not re-notified. Local writes seed the observer
snapshot before their normal notification. Missing individual fields resolve to
definition defaults. Deleted records are reset only after a successful direct
read confirms absence, since a paged traversal is not an atomic DB snapshot.

If a DB read fails, the previous snapshot is retained and the next pass retries.
One failed scope does not stop the others. An invalid/blank status template also
retains the known template; deleting the status record restores the default.
The synchronizer is read-only: it never writes stale cached values back to D1.
Warnings omit provider exception messages and setting payloads.

Plugins that maintain configuration through GuildSettingsService or
UserSettingsService registered listeners now receive remote changes. Plugins
with their own unrelated caches/storage require their own refresh logic.

Status placeholders `{servers}`, `{guilds}`, `{users}`, `{shards}`, `{uptime}`
remain local runtime statistics. Sharing the template does not aggregate counts
across machines, and user cache sizes cannot be summed as unique user counts.
