# Common Assets protocol 1

OXE provides this portable editor/runtime boundary. GUI and future MCP clients use the same operation dispatcher. The editor UI, MCP transport server, simulator and custom-code translator are future components; this release supplies the engine foundation.

## Portable project

Project: `{"schemaVersion":1,"projectId":"demo","revision":0,"assets":[]}`.
Asset: `{"id":"welcome","type":"discord.embed","typeVersion":1,"data":{},"references":[]}`.

IDs match ASCII `[a-z][a-z0-9_.-]{0,95}`. Type versions are integers 1..2147483647. Revisions are integers 0..9007199254740991. JSON is at most 4 MiB UTF-8, 1024 assets, 128 explicit references/asset and depth 64. Duplicate keys, unknown envelope fields, duplicate IDs/references, dangling references, nonfinite numbers, unsafe integer literals, invalid Unicode scalars and non-JSON objects are rejected. Numbers use IEEE-754 binary64 comparisons; integer schemas require integer JSON representations (1.0 is a number, not an integer). Enum equality compares numeric values recursively. JSON byte formatting/order is not a canonical cross-language hash format.

## Extensible types

Owners register `(type,typeVersion)` with a validation schema and opaque UI JSON. Collisions fail; 1024 types/catalog and 64 types/owner. Schema and UI each have a 64 KiB UTF-8 limit. A workspace shares one live catalog across at most 64 isolated projects. Plugin shutdown removes its registrations, while asset data survives. Unknown versions remain editable/exportable drafts with `unsupported_type` diagnostics. Native compiler snapshots freeze both project and catalog.

Schema subset: `type`, `properties`, `required`, `additionalProperties` (boolean), `items`, `maxItems`, `maxLength`, `minimum`, `maximum`, `enum`, `assetType`. Unknown keywords fail; schema nesting max 32. String lengths count Unicode scalar values; Discord adapter limits use UTF-16 units where Discord does. `assetType` applies to a string naming a declared existing reference of the specified target type. Schema payload errors are capped at 128 per asset; reference diagnostics are separate. Diagnostic codes: `unsupported_type`, `invalid_data`, `invalid_reference`. Diagnostics are data, structural errors are operation errors. Diagnostic arrays are not guaranteed to be sorted across transports.

Internal modules and trusted in-process plugins can register arbitrary type IDs through the registry. External plugins can register only `<plugin-id>.*` under their own owner via the SDK; IPC exposes bounded `types.list` metadata and `types.get`, and forbids editing projects. Namespace ownership is checked by the Engine. Extension descriptors are not executable handlers: a plugin supplies its own rendering/compilation when needed.

## Edits and AI-native operations

`project.replace` uses compare-and-swap: current revision and candidate revision must equal expectedRevision; projectId cannot change; successful edit returns revision+1. Structural/reference-envelope failures cannot commit. Payload/type diagnostics permit draft saves; they prevent validated resolution. Snapshots are owned copies. Undo/redo are new edits with monotonically increasing revisions; history is session-local and bounded to 32 snapshots / 8 MiB combined. A new edit clears redo. Restore preserves project revision and resets history.

Read operations: `capabilities`, `operations.describe`, `types.index`, `types.get`, `types.list`, `project.get`, `project.validate`, `project.history`, `asset.get`, `asset.resolve`.
Edit operations: `workspace.open`, `workspace.import`, `workspace.close`, `project.replace`, `project.undo`, `project.redo`.
The exact arguments, effects and routing are in `editor-operations.json`, returned by `operations.describe`. Workspace operations use direct arguments; project operations use `{projectId,arguments}`. The single-project dispatcher receives arguments directly. Unknown operations/extra fields fail. Prefer compact type index + individual descriptors over full catalog responses.

An AI reads capabilities and descriptors, gets a snapshot, proposes a candidate, validates it, and commits with the read revision. A competing GUI edit produces a revision conflict; the AI must reread and recalculate, never retry by blindly changing only expectedRevision. GUI and AI share the same validations and history. The eventual MCP server must provide user/workspace access control, bounded frame sizes, error mapping, diff previews and explicit authority for external effects. No network listener, credentials or authentication are introduced by this dispatcher.

## Persistence boundary

`AssetProjectStore` accepts a trusted local directory and writes `<projectId>.json`. Load is bounded and verifies identity. Save uses a per-project OS lock, expected *disk* revision, a same-directory temporary file, fsync and atomic replacement. A missing expected revision means create-only. Updates must contain a newer revision; multiple in-memory edits may be saved together. Stale disk state, equal/older snapshots, links/reparse points and unavailable atomic replacement fail. File-system durability after power loss depends on the OS/filesystem; directory fsync is not promised.

Memory edits and file saves are separate explicit operations. Save failure leaves the in-memory draft intact and must be displayed as unsaved by the editor. A caller tracks the last successfully saved disk revision, saves under the model/editor lock, and only marks saved after success. Closing a workspace entry is not autosave, and does not invalidate references retained by plugins or frozen compiler snapshots. A trusted directory is required: these checks are not a sandbox against an attacker replacing ancestors concurrently.

## Runtime support

Built-ins: `discord.embed`, `discord.message`, `discord.command`, `discord.components`, `core.flow`. JDA/Serenity adapters build native Embeds, messages, button rows and slash commands from a frozen validated revision. Message mentions/reply pings default off; commands explicitly use guild context and guild installation. Native constraints are checked during compilation; generic project validation alone is not a complete Discord preflight. Commands must be passed to existing registration APIs explicitly; sending is explicit. No automatic Discord traffic occurs on import/edit.

`core.flow` is a portable declaration only; no general interpreter is implemented. Arbitrary Java/Rust snippets are not portable Common Assets. Engine-specific code conversion, a GUI editor, a Discord simulator/sandbox, a network MCP server and production deployment are outside this release. Switching engines preserves portable projects, with engine-native behavior checked by the shared fixture; it does not guarantee automatic migration of all plugin/runtime behavior.

## Offline evidence

`example-project.json` compiles through actual JDA/Serenity adapters. `validation-vectors.json` supplies 17 schema cases and 9 project acceptance cases to both test suites. Native observable semantics are compared by the Ads workspace `tools/common-assets/check_parity.py`. Neither test needs Discord credentials or an Engine startup.
