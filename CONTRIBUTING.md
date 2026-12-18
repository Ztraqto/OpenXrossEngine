# Contributing to OpenXrossEngine

OpenXrossEngine is distributed under the Apache License 2.0. See [LICENSE](LICENSE).

## Design rules

- Keep Engine infrastructure provider-neutral.
- Put reusable contracts in `com.ztraqto.openxross.api` and implementation details outside it.
- Do not add application-specific business logic or deployment secrets to Engine code.
- Preserve compatibility for existing normal plugins unless a breaking change is explicitly versioned.
- Add tests for bootstrap/shard behavior when changing System Plugin or Shard APIs.
- Keep privileged System Plugin behavior deterministic and fail closed on malformed metadata/trust configuration.

## Before submitting a change

Use JDK 17. Run `./gradlew stageRelease publishToMavenLocal` from the repository root.
Build the examples with `./gradlew -p examples/plugin-template build` and
`./gradlew -p examples/system-plugin-template build`. Check the staged files for
generated artifacts and credentials. Report security issues through [SECURITY.md](SECURITY.md).
