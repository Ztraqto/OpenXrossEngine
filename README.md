# OpenXrossEngine

> Ztraqto namespace: `com.ztraqto.openxross`. OpenXrossEngine 2.0.1 uses the Ztraqto `com.ztraqto.openxross` namespace introduced for the public OSS line. The `com.ztraqto.openxross` namespace replaces the pre-release `org.nestware.xross` package namespace.

OpenXrossEngine is a reusable Java 17 runtime for Discord bots. It provides
slash-command registration, hot-reloadable plugins, shared settings, voice,
localization, transactional plugin hot updates, and interchangeable XrossDB storage.

The public Java package is `com.ztraqto.openxross`. This is a breaking namespace
change from the pre-release `org.nestware.xross` package, so existing Xross plugins
must update their imports when migrating to this release. Product identity is supplied by the
embedding Bot rather than hard-coded in the engine.

## Voice in 2.0.1

### Per-user voice audio

Use `com.ztraqto.openxross.service.VoiceService` to process each speaker separately.
Receiving is off by default. Inform participants and obtain consent first.

```java
var voice = engine.getServiceManager().getService(VoiceService.class);
voice.connect(channel);
VoiceService.Subscription subscription = voice.receiveUserAudio(channel, consentingUserIds,
        (userId, pcm) -> processor.offer(userId, pcm));
```

For raw Opus, replace the PCM subscription with the following call.

```java
VoiceService.Subscription subscription = voice.receiveUserOpus(channel, consentingUserIds,
        (userId, frame) -> opusQueue.offer(userId, frame));
```

`VoiceService.OpusFrame` provides `payload()` (one raw Opus packet, without
RTP or Ogg headers), `sequence()` (unsigned 16-bit), `timestamp()` (unsigned
32-bit, 48 kHz RTP clock) and `ssrc()` (unsigned 32-bit). The listener owns
the payload array. Packets arrive without PCM decoding, reordering or loss
concealment. Track sequence wraparound and stream changes per speaker.
Close the current subscription before switching between PCM and Opus.

Pass a nonempty `Set<Long>` of consenting user IDs. Supply a nonblocking processor
with a bounded queue. Both callbacks run on JDA's audio thread. The PCM listener owns each fresh
buffer of signed 16-bit big-endian stereo PCM at 48 kHz. Frames arrive per speaker
without mixing, silence padding or automatic storage.
Call `subscription.close()` on consent withdrawal, disconnect, channel change or
plugin unload. Discard queued audio as appropriate. Close and resubscribe to
change the ID set. Only one receiver can own a guild. Delivery pauses outside the
selected channel or when self-deafened. A listener exception disables delivery
until the subscription is closed and replaced.

Discord voice uses libdave-jvm for DAVE encryption. The distribution includes
Windows x64, Linux glibc x64/arm64 and macOS natives. The bot needs permission
to connect and must be able to hear the channel.

## Other features introduced in 2.0.0

Plugins can send announcements to a system channel or a uniquely named channel using [ChannelUtil](docs/CHANNEL_UTIL_2.0.md). OXE can use SoraneDB and join a compatible Quicluster; the interoperability tests and their limits are described in [Sorane interoperability](docs/SORANE_INTEROP_2.0.md).

Supervisor starts and monitors the Engine and supports an experimental live reload. See [Supervisor](docs/SUPERVISOR_2.0.md) for startup, plugin handoff requirements, supported topologies, and current limitations.

## Quicluster (1.11.2)

Quicluster enrolls an additional machine into an existing AUTO cluster through Xross Console. See [Quicluster](docs/QUICLUSTER.md) for setup and upgrade compatibility.

## Common Assets and AI-native editor foundation (1.10.1)

Portable Embeds/messages/commands, plugin-extensible schemas, multi-project editing and Undo/Redo share one local operation API for GUI and future MCP clients. `operations.describe` provides the machine-readable contract. See [Common Assets](docs/COMMON_ASSETS.md), [offline example](examples/common-assets/README.md). The GUI, network MCP server and Discord simulator are future work.

## Baton plugin updates (1.10.0)

Opt-in Baton protocol 1 waits for accepted asynchronous work before replacing a compatible plugin JAR. See [Baton](docs/BATON_1.10.0.md). Initial Engine migration requires a controlled restart.

## Build and run

```powershell
Copy-Item xross.config.example.json xross.config.json
./gradlew.bat test
./gradlew.bat run --args="--config xross.config.json --mode combined"
```

Java 17 is required. `xross.config.example.json` contains placeholders and uses
the `local` backend, so PostgreSQL is not required for a first run. The real
`xross.config.json` is git-ignored to reduce accidental credential commits.

Set the engine-facing Bot name under `product.name`. This controls product text
rendered by OpenXrossEngine. If omitted, the authenticated Bot username is
automatically used after Discord login. The Discord application name itself
remains managed in the Discord developer settings.

Runtime modes:

- `combined`: Bot and local XrossDB runtime in one process
- `bot`: Bot using a remote private XrossDB runtime
- `database`: XrossDB runtime only

## Encrypting the configuration (EEOB, 1.8.0)

Add `"eeob": true` to `xross.config.json` (and optionally
`"eeob_list": ["config/secrets.json"]`) and start the engine. On that start the files
are encrypted into `eeob/`, verified and the plaintext is erased; later starts decrypt
in memory only. Drop a new plaintext file and restart to update it. The master key is
sealed with Windows DPAPI, systemd-creds + TPM2, or an external key file
(`XROSS_EEOB_KEY_FILE`, recommended for Docker), so a copied `eeob/` folder does not
open on another machine.

```text
bin/OpenXrossEngine --config xross.config.json --eeob-status
bin/OpenXrossEngine --config xross.config.json --eeob-rollback
bin/OpenXrossEngine --config xross.config.json --eeob-disable --confirm
```

Plugins read EEOB-protected files with `getEeobFiles().readJson("config/secrets.json")`,
which also works when EEOB is disabled. Full specification, threat model and
deployment examples: [`docs/EEOB_1.8.0.md`](docs/EEOB_1.8.0.md).

## Staged rollout by ring (Ring Rollout, 1.9.0)

A plugin can define an ordered list of rings (for example `Private`, `Beta`, `Release`;
index 0 is the most advanced) and receive a live policy that assigns each Guild or Shard
to a ring and switches features per ring, Shard or Guild, without a restart. The engine
does not fetch policies; the plugin passes them to `getRingRollout().apply(...)`.

```java
RingRollout rollout = defineRingRollout(new RingRolloutDefinition(
        "my-service", List.of("Private", "Beta", "Release"), "Release"));
rollout.registerFeature(RolloutFeature.rolledOutThrough("my.feature", "Beta"));
boolean on = rollout.enabled("my.feature", RolloutContext.guild(guildId));
```

Commands can be gated with `@Ring("Beta")` or `@Ring(value = "Beta", feature = "my.feature")`.
Without a defined Ring Rollout, behaviour is identical to 1.8.0. Full specification
(Japanese): [`docs/RING_ROLLOUT_1.9.0.md`](docs/RING_ROLLOUT_1.9.0.md).

## Release build on Windows

Run:

```text
release.bat
```

The release helper verifies the Gradle 8.14.4 wrapper, runs tests/build/sources/Javadoc, and creates both the full allowlisted source ZIP and the narrower GitHub-public source ZIP. Artifacts are staged in `build/release`; application ZIP/TAR files are in `build/distributions`. `build-release.bat` and `package-release.bat` can also run independently. Dependency versions and checksums are recorded in `gradle.lockfile` and `gradle/verification-metadata.xml`.


## Database backends

Set `database.backend` in `xross.config.json`:

- `local` (recommended for small Bots): persists settings, bans, plugin data,
  and legacy records in `data/xross-local.json`. Use from one XrossDB process only.
- `memory`: requires no files or external database. All state is lost at shutdown.
- `postgres`: persistent production backend for larger or distributed Bots.

For a running PostgreSQL server, the explicit first-run flag can create the
configured login role and database before the engine starts:

```powershell
./gradlew.bat run --args="--config xross.config.json --mode combined --db-backend postgres --auto-db-setup"
```

Configure `database.setup.adminUrl`, `adminUser`, and `adminPassword` first.
The setup is idempotent and never changes an existing role or database. It does
not install or start the PostgreSQL server. Do not expose the XrossDB HTTP port
to the public Internet.

To migrate a local Bot later, change `database.backend` to `postgres`, configure
the PostgreSQL connection, stop every process using the local file, and run
once with:

```powershell
./gradlew.bat run --args="--config xross.config.json --mode combined --migrate-local-to-postgres --auto-db-setup"
```

The migration copies settings, bans, plugin data, and any legacy records. It is safe to
resume after interruption, refuses to overwrite different target records, and
keeps the local JSON file as a backup. Record revision counters restart in the
PostgreSQL backend, while payload contents are preserved.

## Embed in another Bot

Use the published coordinates after installing to a local Maven repository:

```powershell
./gradlew.bat publishToMavenLocal
```

```gradle
repositories {
    mavenLocal()
    mavenCentral()
    maven {
        url = uri('https://maven.lavalink.dev/snapshots')
        content { includeGroup 'moe.kyokobot.libdave' }
    }
}

dependencies {
    implementation 'com.ztraqto.openxross:openxross-engine:2.0.1'
}
```

An embedding application may supply its identity without modifying the engine:

```java
var configuration = XrossArguments.parse(args).withProduct(
        new XrossProductConfiguration(
                "My Bot",
                "my-bot-partner",
                LocalDate.of(2026, 8, 26)
        )
);
new XrossEngine().start(configuration);
```

## Plugins

Start with `examples/plugin-template`. Runtime plugin JARs belong in the
process working directory's `plugins` folder. OpenXross 1.6.0 intentionally
treats every installed plugin as **trusted in-process code**; the old per-plugin
Permission and fingerprint-approval systems are no longer part of the active
runtime. Installing or replacing a JAR in `plugins/` is the administrator's
trust decision. Manifest `Class-Path` and JAR indexes are still rejected so the
loaded artifact remains self-contained.

Plugins may opt into runtime replacement with:

```json
"runtimeOverwrite": true
```

The flag on the **currently running version** controls whether it may be
unloaded while the Bot is running. If false, a changed JAR is detected but is
deferred until the next restart. If true, OpenXross stages an immutable copy of
the new JAR, unloads the old plugin, waits at least one second, then loads the
new version. If the new version fails, OpenXross restores the verified old
snapshot. The normal target is to finish the swap within ten seconds; a plugin
whose lifecycle callback blocks indefinitely cannot be safely force-killed by
the JVM and will be reported as a lifecycle fault. See `SECURITY.md`.

## Engine command

In 1.7.0, server managers can run `/debug [channel]` to see the Bot's effective
permissions and cached text channels. `/auto setup [channel] [plugin] [apply]`
collects plugin requirements and gives setup instructions. `apply:true` grants
only missing Bot member permissions in the selected text channel when both the
manager and Bot can manage permissions there. Sync new command definitions with
`/xross sync-guild` or `/xross sync-global`. Plugins declare requirements
through `XrossPlugin#getSetupRequirements(Guild)`.

Gateway intents (1.9.4): by default the engine requests only non-privileged
intents (`GUILD_MESSAGES`, `GUILD_VOICE_STATES` plus JDA's non-privileged
defaults) and never reads message content. Privileged intents are explicit
opt-ins, and each must also be enabled in the Discord Developer Portal:
`XROSS_ENABLE_MESSAGE_CONTENT=true`, `XROSS_ENABLE_GUILD_MEMBERS=true`,
`XROSS_ENABLE_GUILD_PRESENCES=true` (JVM properties
`-Dxross.messageContent.enabled`, `-Dxross.guildMembers.enabled`,
`-Dxross.presence.enabled` take precedence). The requested intents are logged at
startup.

`XROSS_MEMBER_CACHE_PROFILE=LEAN` skips eager member chunking and uses JDA's
selective default member cache; when it is unset the engine uses `FULL` if
`XROSS_ENABLE_GUILD_MEMBERS=true` and `LEAN` otherwise. An explicit `FULL`
without `XROSS_ENABLE_GUILD_MEMBERS=true` fails startup. LEAN can make lookups
for members outside the cache unavailable; use FULL for plugins that need
complete member or presence snapshots. `XROSS_ENABLE_GUILD_PRESENCES=true`
requires FULL (hence GUILD_MEMBERS) and the privileged Presence Intent. The
engine fails startup for the incompatible LEAN + Presence combination.
Since 1.7.1 the presence opt-in enables both the `GUILD_PRESENCES` intent and
JDA's `ONLINE_STATUS` member cache (1.7.0 enabled only the intent, so every
member reported OFFLINE). The JVM system property `-Dxross.presence.enabled=true`
is honored as well and takes precedence over the environment variable.
See [the 1.7.1 scale and security guide](docs/SCALING_AND_SECURITY_1.7.1.md)
for rollout constraints and verification points.

OpenXrossEngine 1.6.1 exposes real Discord subcommands:

- `/xross version` - shows the engine version, shard mode, and active shard total.
- `/xross sync-guild` / `/xross sync-global` - publish current command definitions.

Since 1.9.4 the global command set is synced automatically at startup when its
fingerprint changed (`XROSS_COMMAND_AUTOSYNC=false` disables it, `--sync-commands`
forces it); the legacy `!xross` text command was removed. See
[Command sync](docs/COMMAND_SYNC_1.9.4.md).
- `/xross delete-guild confirm:true` / `/xross delete-global confirm:true` - remove stale command definitions.

The runtime contains a temporary compatibility path for old 1.1.x Discord-side
`/xross action:*` definitions so an existing installation can perform its first
command resync after upgrading. New command definitions should use subcommands.

## Compatibility

The current Editor wire prefixes (`XE4`, `XE4E`, and `XE4C`) and the legacy
`.xe4a` apply-file extension remain supported so Xecute deployments can migrate
without invalidating existing sessions or encrypted settings. New integrations
may also use `.xrossa` apply files.


### DBP removal in 1.4.1

The former Discord Bot Protocol (DBP) has been removed from OpenXrossEngine 1.4.1.
`DBPService`, packet/signature/replay classes, DBP configuration keys and DBP tests are no longer part of the Engine.
Applications that used DBP must migrate to an explicit authenticated service API or an application-specific transport.

## Open-source preparation

The project uses Apache-2.0. Commit `xross.config.example.json` and keep real
configuration, AI credentials, data, logs, and plugin binaries private.
The public source ZIP uses an explicit allowlist; do not ZIP an operating Bot directory.
Review the final repository's complete history before publishing. See
`OPEN_SOURCE_READINESS.md`, `SECURITY.md` and `CONTRIBUTING.md`.

## System plugins and external infrastructure providers (1.1)

OpenXrossEngine 1.1 introduces privileged **System Plugins**. They are loaded
from `system-plugins/` before internal services and Discord, and are intended
for infrastructure integrations such as external storage, cache, cluster
coordination, and metrics. They are separate from normal hot-reloadable
application plugins. `system-plugin.json` may declare `requires` plugin IDs;
OpenXross validates missing dependencies and cycles before executing plugin code.

The first provider contract is `XrossDbClientProvider`. Set
`systemPlugins.databaseProvider` to a registered provider ID to replace the
built-in XrossDB client without rewriting OpenXross services. The default is
`xrossdb`, preserving existing behavior.

System plugins are privileged JVM code and are not sandboxed. OpenXross 1.6.1
no longer uses the old trusted-fingerprint gate: placing a JAR in
`system-plugins/` is the trust decision. A system plugin may declare
`"runtimeOverwrite": true` to opt into the same staged one-second-or-longer
runtime swap and rollback model. Infrastructure providers that are already
bound directly into Engine state, especially the active external database
provider, are deliberately restart-only even when the metadata requests runtime
overwrite.

See the system plugin API documentation and
`examples/system-plugin-template` before implementing a provider such as a
Cloudflare D1 gateway.

## Shard service (1.1)

`ShardService` exposes deterministic guild-to-shard assignment, local shard
ownership checks, operational snapshots, and READY/DISCONNECT/RESUME/RECREATE/
STOPPING/SHUTDOWN lifecycle hooks.
The shard configuration also supports explicit startup/shutdown timeouts and
inclusive shard ranges for multi-process deployments.

## Automatic and multi-machine sharding

`shards.mode` controls the Discord shard topology:

- `fixed` (default): use `totalShards`/`shardIds` exactly.
- `recommended`: resolve Discord's current recommendation once at startup.
- `auto_scale`: use Discord Get Gateway Bot and only scale **up** when the recommended shard count increases. Automatic down-scaling is intentionally disabled.

OpenXrossEngine 1.6.1 includes a first-class cluster Xross Orchestrator. Set `cluster.mode` to `auto` on every machine and point every node at the same shared `XrossDbClient` provider. The same configuration can be deployed to all machines; only `cluster.nodeId` must be unique.

```json
"cluster": {
  "mode": "auto",
  "clusterId": "my-bot-production",
  "nodeId": "node-a",
  "leaderEligible": true,
  "maxShardsPerNode": 0,
  "heartbeatSeconds": 10,
  "nodeTimeoutSeconds": 45,
  "coordinationLossTimeoutSeconds": 25
},
"shards": {
  "mode": "auto_scale",
  "totalShards": 1,
  "shardIds": [],
  "autoScaleCheckSeconds": 300,
  "autoScaleMaxShards": 0
}
```

In `cluster.mode=auto`, nodes register themselves in the shared Xross Orchestrator. One eligible node holds a renewable leader lease. The leader plans deterministic low-churn shard assignments, reacts to node joins/leaves, and increases the global shard total when Discord recommends a larger topology. No manual `shardIds` assignment is required.

Topology replacement uses a safety-first barrier: the leader publishes a `PREPARING` generation, all live nodes stop their old local shards and acknowledge the generation, then the leader promotes it to `ACTIVE`. New local JDA runtimes start under a shared startup lease. If the shared coordination plane is unreachable for longer than `coordinationLossTimeoutSeconds`, a worker disconnects its local Discord shards before the leader is allowed to consider that node dead and reassign them.

`cluster.mode=static` retains traditional manual multi-process deployments. `cluster.mode=off` keeps the single-process behavior from 1.1.x.

OpenXross 1.4.1 intentionally does not perform parallel zero-downtime old/new topology overlap. Discord supports that deployment pattern, but a generic engine needs stronger fencing and event-deduplication guarantees before enabling it safely.

See the cluster configuration and operational guidance in this document.

## Shared Editor settings (1.9.1)

All nodes automatically refresh shared Bot status templates and notify Guild/user
setting listeners. Use the same XrossDB on every node. See
[Shared settings](docs/SHARED_SETTINGS_1.9.1.md) for timing, scope and migration.
