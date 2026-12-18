# Open-source publication readiness

OpenXrossEngine 2.0.0 is prepared as Apache-2.0 source. `gradlew githubSourceZip` builds the public source archive from an explicit allowlist, checks required files and scans for several common credential formats. The scan is not exhaustive. Review the archive and any changes before publication.

Local consolidated historical notes and product-specific design material are excluded from public archives and ignored by Git. Plugins run as trusted in-process code; see `SECURITY.md` before deployment.

Before publishing:

1. Inspect the proposed GitHub source ZIP and scan every branch, tag and commit of any repository that will be made public. Rotate any genuinely exposed credentials.
2. Verify ownership and license rights, review third-party notices and dependency advisories, and configure a private vulnerability-reporting channel.
3. Run the tests, `stageRelease`, and validate the generated artifacts. Test the intended deployment, including Discord and multi-machine operation where applicable.
4. For Maven Central, complete the ownership and signing steps in `PUBLISHING_MAVEN_CENTRAL.md`.

This source snapshot contains no Git history, so it cannot establish that an existing repository history is safe. Local tests do not prove safety of live deployments, external providers, downstream plugins or native libraries.
