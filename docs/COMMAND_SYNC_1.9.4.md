# Automatic command sync and gateway intents (1.9.4)

## Fingerprint sync

After Discord is READY (all configured shards started) and plugins have registered
their commands, the engine builds the global command list (`CommandService`),
serializes every command with JDA `toData()` into canonical JSON (object keys sorted,
array order kept), sorts the commands by name (then type) and takes the SHA-256 of
the result: the **fingerprint**.

State lives in `data/command-sync-state.json` (relative to the working directory;
`data/` is already git-ignored and is where the local database lives). Override the
path with `XROSS_COMMAND_SYNC_STATE_FILE` or `commands.stateFile` in `xross.config.json`.

```json
{ "applicationId": "123", "scope": "global", "fingerprint": "…64 hex…",
  "commandCount": 14, "syncedAt": "2026-10-09T00:00:00Z" }
```

| Situation | Action |
| --- | --- |
| state file missing/unreadable, other application id, other fingerprint | one bulk overwrite (`updateCommands().addCommands(...)`) |
| same application id and fingerprint | skipped, info log |
| `--sync-commands` | bulk overwrite regardless of fingerprint |

The state file is written only after Discord accepted the overwrite. A failure is
logged as an error, leaves the state unchanged, and is never retried in a loop; the
next trigger (restart, command-set change, `--sync-commands`, `/xross sync-global`)
tries again. A successful `/xross sync-global` also updates the state file.

## Command-set changes after READY

Registering or unregistering commands (plugin enable, disable, reload, unload)
schedules a re-check after a 10 second debounce; bursts collapse into one check, and
an unchanged fingerprint is a no-op.

## Which node syncs

Only the node that currently owns **shard 0** (`ShardManager#getShardById(0) != null`)
performs the global sync; in a single-node runtime that is always the node. In a
cluster the other nodes log "does not own shard 0" and do nothing. A node that takes
over shard 0 at runtime (shard failover / reassignment) re-checks after the debounce.
Each node keeps its own state file, so after shard 0 moves to a host without a state
file one extra, idempotent overwrite can happen.

## Controls

| Control | Effect |
| --- | --- |
| `XROSS_COMMAND_AUTOSYNC` / `commands.autoSync` | `false` disables automatic sync (default `true`) |
| `--sync-commands` | force one sync on this start (also works with autosync disabled) |
| `XROSS_COMMAND_SYNC_STATE_FILE` / `commands.stateFile` | state file location |

## Gateway intents

Default intents are non-privileged: `GUILD_MESSAGES` and `GUILD_VOICE_STATES` on top of
JDA's non-privileged defaults. The engine no longer reads message content (the `!xross`
text command was removed).

| Opt-in | Adds | Portal setting |
| --- | --- | --- |
| `XROSS_ENABLE_MESSAGE_CONTENT=true` (or `-Dxross.messageContent.enabled=true`) | `MESSAGE_CONTENT` | Message Content Intent |
| `XROSS_ENABLE_GUILD_MEMBERS=true` (or `-Dxross.guildMembers.enabled=true`) | `GUILD_MEMBERS` | Server Members Intent |
| `XROSS_ENABLE_GUILD_PRESENCES=true` (or `-Dxross.presence.enabled=true`) | `GUILD_PRESENCES` + `ONLINE_STATUS` cache | Presence Intent |

The JVM property takes precedence over the environment variable; only a
case-insensitive `true` enables. Startup validation (fail fast, before any network
work): member cache profile `FULL` needs `GUILD_MEMBERS`; presence needs `FULL` and
`GUILD_MEMBERS`; `LEAN` + presence is still rejected. When `XROSS_MEMBER_CACHE_PROFILE` is
unset the profile is `FULL` with `GUILD_MEMBERS`, `LEAN` without. The requested intents are
logged at startup.
