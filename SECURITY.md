# Security notes

OpenXrossEngine loads ordinary plugins and privileged System Plugins into the Bot JVM. Neither mechanism is a security sandbox.

## Trusted plugin model in 1.6.0

OpenXrossEngine 1.6.0 removes the old Plugin Permission and plugin-approval gates. Code placed by an administrator in `plugins/` or `system-plugins/` is trusted in-process code with the effective privileges of the Bot process. Do not install JARs from untrusted sources. Review source/provenance, keep plugin directories writable only by the deployment administrator, and use least-privilege credentials for the Bot process.

`runtimeOverwrite` is a lifecycle-safety declaration, not a security permission. The flag on the currently running artifact controls whether OpenXross may unload it during execution. Runtime swaps use private immutable snapshots and rollback. OpenXross waits at least one second between old-plugin shutdown and new-plugin activation and targets completion within ten seconds. A plugin lifecycle method that blocks indefinitely cannot be safely force-terminated by Java; such plugins should keep `runtimeOverwrite` disabled.

Manifest `Class-Path` entries and JAR indexes are rejected so a reviewed plugin artifact cannot silently extend its runtime class path through those mechanisms.

## Release inputs and credentials

Use `release.bat` or `./gradlew stageRelease`. The public source archive uses the allowlist in `gradle/release.gradle`; do not ZIP an operating Bot directory. Runtime data, logs, plugin binaries, local AI settings, `.env` files and private keys do not belong in public source. `.gitignore` also covers the legacy `xecute.aits.config.json` and `xecute.aits.settings.json` paths. Review new resource paths before adding them to the release allowlist.

Dependencies are locked in `gradle.lockfile` and SHA-256 verified through `gradle/verification-metadata.xml`. Treat updates to either file as changes to trusted build inputs. Review upstream checksums and vulnerability advisories before regenerating verification metadata.

## Authentication and storage

OpenXrossEngine 1.4.1 removed the former Discord Bot Protocol (DBP). Do not depend on Discord messages as a hidden inter-process control channel; use authenticated, bounded external service APIs or the Xross Orchestrator storage contracts instead.

Keep XrossDB on loopback or a private network behind a TLS reverse proxy. Gateway bearer credentials authorize the whole database and belong only to trusted Bot processes. Console logs are visible to everyone who can read the selected Discord channel, so use a private administrator channel. Xross Console defaults to lifecycle notices only; legacy approval-named scope values are accepted only as stored-setting migration aliases. Plugins must not log credentials or personal data.

## System Plugins

System Plugins load before Engine services and Discord and can register infrastructure providers. Treat them as fully trusted application code. Keep `runtimeOverwrite` false for components that cannot safely release all resources while running. OpenXross automatically forces the active external database provider to restart-only because Engine services can retain direct references to it.

## External providers

A remote storage provider such as Cloudflare D1 should be accessed through a narrowly scoped authenticated service API. Protect requests against tampering and replay, and keep financial/authorization decisions on the trusted server side.

## Public disclosure

[Report vulnerabilities privately through GitHub Security Advisories](https://github.com/Ztraqto/OpenXrossEngine/security/advisories/new). Do not publish credentials, exploit details for an unfixed deployment, or production configuration in public issues.
