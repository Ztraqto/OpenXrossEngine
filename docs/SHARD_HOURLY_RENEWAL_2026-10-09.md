# Hourly shard ownership renewal

Implemented in the 1.9.4 source tree on 2026-10-09. This is a new build, not the JAR deployed by the policy-compliance rollout. No runtime installation or restart has been performed for this change.

## Behavior

- STATIC failover ownership renewal defaults to 3,600 seconds. The coordination and local health checks retain the existing heartbeat interval (normally 10 seconds).
- The ownership lease is `max(nodeTimeoutSeconds, 3 * renewalSeconds + 1)`, normally 10,801 seconds. Other cluster modes retain their existing timings.
- A stable home shard makes no intermediate lease reads or writes. A vShard still polls ownership and home-return requests at the coordination interval, but only renews its lease hourly.
- Failover, cold restarts and handback can wait for the long shared lease to expire. The owner explicitly accepted delayed recovery. Manual renewal extends that wait.
- A local watchdog still fences expired local ownership independently of database calls. Discord health failures still stop local ownership using the existing health grace periods.

## Xross Console

Use `/xross-console action:renew-shards`. Existing Bot-administrator authorization applies, and results are ephemeral. The command updates healthy, currently owned shards on the node handling the interaction. It is not a fleet-wide update or a forced takeover. It never revives expired local ownership, acquires another node's lease, or cancels a handback drain. In unsupported modes or on database failure, it returns an error; a multi-shard update may have partially completed before an error.

Requests execute on the existing coordination executor. Successful manual renewals reset the hourly automatic-renewal timer.

## Configuration / rollback

Set `cluster.shardLeaseRenewalSeconds` in local JSON configuration or `XROSS_CLUSTER_SHARD_LEASE_RENEWAL_SECONDS` in the environment. The default is 3,600. Set 10 to restore the earlier interval; the normal 45-second lease is then used on newly acquired ownership. Restarting with a shorter interval does not erase previously committed long leases: their safety barrier still applies.

## Verification

- Gradle `test jar --offline`: 245 tests, zero failures/errors/skips.
- New coverage: intermediate home coordination ticks perform no DB operations; hourly renewal; manual renewal and timer reset; rejection of foreign or expired ownership; preservation of draining; unavailable/closed coordinator.
- The existing blocked-database watchdog test now advances to a due renewal before blocking the database, and still verifies that a late response cannot restore expired local ownership.
- Candidate `build/libs/OpenXrossEngine-1.9.4.jar` SHA-256: `be5b293d4cdecd6ce832fcc503f11197b480549338639ab8eca3ed5f09c5cb9c`.
- Runtime and real two-node failover/handback validation remain outstanding.

## Supervisor proposal

Supervisor reporting is a separate mechanism. Its current HTTP exchange also receives STOP/RUN and topology instructions, refreshes takeover-policy files and participates in duplicate-supervisor exclusion. Merely sleeping for one hour would break the existing 45-second contact deadline and 120-second server-side node lease. The owner has been asked whether up to one hour of remote instruction propagation is acceptable. No Supervisor runtime or Worker change has been made while that decision is pending.
