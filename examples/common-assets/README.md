# Common Assets offline example

Import `example-project.json` through CommonAssetWorkspace, inspect operations.describe and validate, then use the native DiscordAssetAdapter explicitly. Type descriptors in builtin-types.json describe the editor fields; editor-operations.json describes operations and argument routing. The same files are used by both engines. See ../../docs/COMMON_ASSETS.md.

OXE: `gradlew.bat --offline -q commonAssetsCheck -PassetProject=<absolute-example-project.json>` (Java 17).

The commands build native Discord payloads locally, without Bot login, token, database or network calls. They do not launch a Discord simulator.

`example-interactive-project.json` additionally covers author/footer/images, button styles and seven command option types. The generated command replies with its referenced fixed message; parameter substitution and a general flow interpreter are future work.
