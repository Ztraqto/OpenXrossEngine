# OXE 1.7.0: scale and security settings

> **Superseded by [SCALING_AND_SECURITY_1.7.1.md](SCALING_AND_SECURITY_1.7.1.md).**
> In 1.7.0, `XROSS_ENABLE_GUILD_PRESENCES=true` enabled the `GUILD_PRESENCES`
> intent but not JDA's `ONLINE_STATUS` cache, so every member reported OFFLINE.
> Use 1.7.1 when presence-based features are required.

## Member cache

`XROSS_MEMBER_CACHE_PROFILE=FULL` preserves the previous behavior: all guild
members are chunked and cached. It is the default, and is required when Ads
uses presence-based audience snapshots.

`XROSS_MEMBER_CACHE_PROFILE=LEAN` disables eager member chunking and uses JDA's
selective default member cache. Use it only when plugins do not need a complete
member snapshot. Uncached member lookups can fail closed; test editor and plugin
flows in a representative guild before rolling it out broadly. The engine
rejects `LEAN` together with `XROSS_ENABLE_GUILD_PRESENCES=true` at startup.

## Discord traffic and command responses

- Enable `XROSS_ENABLE_GUILD_PRESENCES=true` only with the privileged Presence
  Intent enabled in the Discord Developer Portal and `FULL` member cache.
- `/help` command mentions refresh asynchronously. The cache is separated by
  guild, expires after five minutes, and retains at most 128 guild entries.
  Command names remain available while mentions load.
- The Discord console retains at most 1,000 recent log lines. Under sustained
  bursts, older lines are discarded instead of allowing memory growth.
- `/auto setup` runs at most eight concurrent requirement scans. A busy
  response asks the administrator to retry.

## Permission boundaries

`/debug` and `/auto setup` are administrator-only and reply privately. The
help buttons perform read-only checks. `apply:true` requires the selected
channel, rechecks the actor's administrator status, and grants only a small
allowlist of missing Bot member channel permissions. Guild permissions and
privileged intents still require a human administrator. Changes are logged.

These changes remove specific unbounded or blocking paths. No production
throughput or memory reduction is claimed without measurement on the target
guild and shard topology.
