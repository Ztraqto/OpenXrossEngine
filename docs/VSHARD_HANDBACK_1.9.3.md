# vShard handback

vShard is an additional JDA session in the same JVM. No files are duplicated and total/Discord shard IDs do not change.

The configured home owner registers its node ID per original shard. A recovered initialized home with memory headroom publishes its process UUID and readiness expiry (2.5 heartbeat intervals). Three stable heartbeat intervals are required. The vShard closes work admission, waits for registered operations and all application guards, and requires two quiet heartbeat intervals. Loss of readiness cancels draining. It disconnects first; the home waits for the unchanged shared lease expiry and distributed IDENTIFY gate. A reservation is pinned to the home UUID and expires if it dies. This reconnects with a short outage; it does not transfer Discord sessions or arbitrary plugin memory.

Applications must register asynchronous and durable work; the engine cannot infer unregistered work. Ads gates delivery and /adup, and blocks handback for queued reports and per-shard verification tasks without a confirmed shared Worker record. Acknowledged future verification tasks are reacquired from the shared Worker queue by the home node. Unacknowledged local-only tasks postpone handback. It never discards work via a forced timeout.

Default timing is 30 seconds of readiness, 20 seconds of quiescence, then the remaining lease barrier (up to 45 seconds) and Gateway connection time. DB failures, inadequate headroom, stale readiness and unfinished work postpone return. Unrelated shards continue. Completed vShard handback is reusable on a future outage, with per-acquisition session epochs rejecting old queues.
