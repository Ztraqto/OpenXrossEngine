# Baton protocol 1 — OXE 1.10.0

Baton extends the existing external plugin lifecycle. A compatible plugin JAR can be replaced while the Engine JVM and its Discord shard connections remain running. Engine/JDA/shared API changes still require a restart. Existing plugins remain protocol 0 and retain their previous behavior.

## Opt in

Implement `BatonPlugin` in the main `XrossPlugin` class and declare:

```json
{
  "runtimeOverwrite": true,
  "batonProtocol": 1,
  "batonDrainTimeoutMillis": 120000,
  "batonOwnedPackages": ["example.plugin", "example.embedded"]
}
```

The timeout must be 1–300000 ms. The main class package is always owned. Declare additional packages containing plugin-specific or embedded classes. Owned classes missing from the new JAR cannot fall back to an old parent JAR. Java, OXE API/core, JDA, Jackson and SLF4J classes stay shared with the parent. A protocol change requires a restart.

## Work contract

Managed JDA listeners registered through `registerEventListener`, slash commands, and PluginBus handlers enter an admission scope automatically. For Baton listeners use JDA `EventListener` / `ListenerAdapter`; arbitrary annotated listener objects are rejected.

Use `BatonTasks.queue(action, success, failure)` instead of detached JDA `action.queue(...)`. Use `BatonTasks.execute(executor, task)` to carry an already admitted scope to an executor. Nested callbacks retain their parent ticket, including during quiesce. Without a current scope these helpers preserve legacy behavior and do not independently create admission.

Plugin-owned recurring timers must use `getBatonWorkTracker().guard(work)`. Independently submitted tasks use `getBatonWorkTracker().execute(executor, work)`, which admits work before submission. A queued task counts until it actually finishes. Executors must run accepted tasks; silently discarding or cancelling queued tasks without closing their tickets will cause a safe drain timeout.

For other asynchronous APIs, hold a tracker `Ticket` until the complete operation and all continuations finish, or return the full terminal `CompletionStage` to `tracker.track(...)`. Calling `retain()` extends accepted work. Ticket close is idempotent. Cancellation signals alone do not establish that an external operation has stopped.

`onBatonQuiesce()` stops recurring producers without interrupting accepted operations or destroying their dependencies. The manager closes admission first. Hooks must return promptly; the configured deadline bounds the tracker wait, not arbitrary plugin hook execution. Do not create untracked threads, timers, callbacks or resources from static initializers. Plugin code is trusted in-process code, not sandboxed.

## Update transaction

1. Debounce changes and copy the candidate to a private verified snapshot. Enforce compressed/expanded size bounds; read every entry and verify CRC and size. Reject duplicate/unsafe paths, JAR indexes and external manifest Class-Path dependencies.
2. Validate metadata and preflight the isolated main class without running its static initializer.
3. Close old-instance admission, call quiesce, and wait for accepted synchronous/asynchronous work.
4. Only after drain, disable/unload old resources and close its loader. Load the candidate from its immutable snapshot with a fresh classloader.
5. If candidate enable fails, quiesce and drain its partial work before cleanup and rollback. Restore the previous verified snapshot. Preserve a source file that has changed again during the update.
6. For supervised runtimes, commit the successful replacement fingerprint to the restart integrity journal before reporting complete success.

A drain failure or interruption leaves the instance quiesced and retained. It does not forcibly unload active code or start another instance. A failed candidate that cannot drain suspends automatic rollback. Inspect logs and recover through a controlled restart after resolving the outstanding operation. Hooks that fail are not automatically resumed.

## Supervisor restart integrity

The Ads Baton supervisor keeps baseline checksum verification for the Engine, libraries, helper, system plugins and scripts. Only an already listed direct `plugins/<basename>.jar` may use the fingerprint of a successfully completed live Baton replacement in `.baton/accepted-plugins.json`. The journal is bound to the baseline manifest SHA-256. Initial enable and failed replacements do not create acceptance records.

The journal detects a changed artifact against a previously accepted fingerprint. It is not a signature, authorization system, or anti-rollback guarantee: the runtime user already controls trusted installed JARs and the unsigned baseline manifest.

A crash after activation but before the atomic journal commit, or a journal write failure, may leave the new instance running while the next supervisor startup rejects its file. Restore the previous JAR whose fingerprint matches the baseline/journal, or install a newly prepared complete bundle with its reviewed baseline manifest. Do not bypass checksum verification or manually approve an unknown artifact by editing the journal.

## Ads integration

The Ads adapter guards recurring work and presence debounce/executor work, and carries admission through JDA reply, report, delivery and review callbacks. Durable delivery intents, report queues and existing idempotency behavior remain the authority for crash recovery. Baton prevents overlapping plugin instances during an in-process replacement; it does not replace those durable safeguards or make incompatible data migrations safe.

Initial migration from OXE 1.9.x requires a controlled restart with a compatible engine and plugin. Later compatible replacements use the same JAR pathname. Plugins remain restart-only unless adapted and opted in.
