# OXE 1.7.1: scale and security settings

This guide supersedes `SCALING_AND_SECURITY_1.7.0.md`. The 1.7.0 guide did not
state the presence cache requirement, and the 1.7.0 engine did not meet it.

## Member cache

`XROSS_MEMBER_CACHE_PROFILE=FULL` preserves the previous behavior: all guild
members are chunked and cached. It is the default, and is required when Ads
uses presence-based audience snapshots.

`XROSS_MEMBER_CACHE_PROFILE=LEAN` disables eager member chunking and uses JDA's
selective default member cache. Use it only when plugins do not need a complete
member snapshot. Uncached member lookups can fail closed; test editor and plugin
flows in a representative guild before rolling it out broadly. The engine
rejects `LEAN` together with guild presences at startup, before connecting to
Discord.

## Guild presences (privileged)

Presence is opt-in and disabled by default. Enable it with either:

- environment variable `XROSS_ENABLE_GUILD_PRESENCES=true`, or
- JVM system property `-Dxross.presence.enabled=true` (honored by the 1.6.1
  production hotpatch; it takes precedence over the environment variable when
  set, so `-Dxross.presence.enabled=false` disables presence even if the
  environment variable is `true`).

Only the literal value `true` (any case) enables it.

When enabled, the engine configures **both**:

| Setting | Why |
| --- | --- |
| Gateway intent `GUILD_PRESENCES` | Discord only sends presence updates when this privileged intent is requested. |
| JDA cache flag `ONLINE_STATUS` | `DefaultShardManagerBuilder.createDefault` disables this flag. Without it JDA drops the status and `Member#getOnlineStatus()` returns `OFFLINE` for everyone, even though presence events arrive. |

1.7.0 enabled only the intent. Presence-based features (for example Ads
audience snapshots) therefore saw every member as offline. 1.7.1 restores the
behavior of the 1.6.1 production hotpatch.

Requirements before enabling:

1. Enable the Presence Intent for the application in the Discord Developer
   Portal. Without it Discord closes the gateway connection (close code 4014).
2. Keep `XROSS_MEMBER_CACHE_PROFILE=FULL` (or unset).
3. Expect more gateway traffic and memory: every member's online status is
   cached. Measure on the target guild and shard topology.

The startup log line `Discord gateway: member cache profile=..., guild
presences=...` shows the effective configuration. `/debug` shows whether the
connected shard has the presence intent.

## Discord traffic and command responses

- `/help` command mentions refresh asynchronously. The cache is separated by
  guild, expires after five minutes, and retains at most 128 guild entries.
  Command names remain available while mentions load. 1.7.1 always clears the
  in-flight marker, also when starting the refresh throws, so a guild can never
  get stuck without mentions.
- The Discord console retains at most 1,000 recent log lines. Under sustained
  bursts, older lines are discarded instead of allowing memory growth.
- `/auto setup` admits at most eight concurrent requirement scans. A busy
  response asks the administrator to retry. Since 1.7.1 the scans run on a
  dedicated bounded executor (daemon threads `xross-auto-setup-worker-*`)
  instead of the JVM-wide common pool, and each scan is interrupted after 30
  seconds with a timeout reply. A scan slot is released exactly once.
- `!xross` text-command replies never ping: every reply sets empty
  `allowed_mentions`, and echoed user input is truncated, Markdown-escaped and
  has its mention syntax broken.

## Permission boundaries

`/debug` and `/auto setup` are administrator-only and reply privately. The
help buttons perform read-only checks. Both commands check the same channel
permissions: View Channel, Send Messages, Embed Links and Read Message History.

`apply:true` requires the selected channel. Immediately before writing, 1.7.1
re-reads the actor from Discord (`retrieveMemberById(...).useCache(false)`)
instead of trusting the member object captured with the interaction, and
requires administrator plus Manage Permissions for the actor and Manage
Permissions for the Bot. Only a small allowlist of missing Bot member channel
permissions is granted. If a timed-out scan resumes, it does not write.

Discord does not let a Bot allow, in a channel overwrite, a permission it does
not itself hold. That case (HTTP 403, error 50013/50001, or JDA's local
permission check) now produces guidance explaining the limitation and what an
administrator must change, instead of a generic failure. Guild permissions and
privileged intents still require a human administrator. Changes are logged.

`/apply` distinguishes user-input problems (invalid, expired or replaced code,
unsupported file, file larger than 64 KB, missing Manage Server) from internal
errors. User-input problems receive a specific localized message and are
logged at DEBUG only; internal errors keep a WARN log with stack trace and a
generic message.

## Supply chain

- `org.mozilla:rhino` is constrained to 1.7.14.1 (GHSA-3w8q-xq97-5j7x).
- `org.mozilla:rhino-engine` still resolves to 1.7.14. No newer release is in
  the local Gradle cache or `gradle/verification-metadata.xml`, and 1.7.1 was
  built offline, so no constraint was added and no checksum was invented.
  rhino-engine is the `javax.script` adapter and delegates to the patched
  `rhino` artifact. Re-evaluate with network access.
- `gradle/verification-metadata.xml` verifies SHA-256 checksums
  (`verify-metadata=true`). PGP signature verification is **disabled**
  (`verify-signatures=false`), unchanged from 1.7.0. Enabling it needs
  resolvable trusted keys and is a separate, explicit decision.

These changes remove specific unbounded or blocking paths and fix a presence
regression. No production throughput or memory reduction is claimed without
measurement on the target guild and shard topology.
