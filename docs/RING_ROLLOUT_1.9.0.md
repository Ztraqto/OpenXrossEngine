# Ring Rollout 実装書 — OpenXrossEngine 1.9.0

## 1. 概要

Ring Rollout は、**1 つの Bot（1 つのビルド）の中で、Guild / Shard ごとに機能や制限を段階的に出し分ける**ための仕組みです。変更は**再起動なしで**反映されます。

- 「Ring（リング）」は段階の名前です。順序付きのリストで、**先頭（index 0）が最も先進的**で、変更を最初に受け取ります。
- 各 Guild / Shard は、ポリシーに従っていずれか 1 つの Ring に解決されます。
- 機能（feature）は Ring ごと、Shard ごと、Guild ごとに `on` / `off` を持てます。
- ポリシー（`oxe.ring-rollout/1` の JSON 文書）は**運用側が作り、プラグインがエンジンに渡します**。エンジン自身はポリシーを取得しません（7 章）。

例（設定例）: `Private`(0) → `Experimental`(1) → `Preview`(2) → `Beta`(3) → `Master_Release`(4)。Private は開発者自身の検証用 Guild、Master_Release は一般向けです。これは一例であり、Ring の名前と数はプラグインが自由に決めます（2〜16 個）。

### 1.1 用語

| 用語 | 意味 |
|---|---|
| service | Ring Rollout を定義する単位の ID（例: `example-service`）。プラグインごとに 1 つ。`^[a-z0-9][a-z0-9.-]{0,63}$`。 |
| ring | 段階の名前。`^[A-Za-z][A-Za-z0-9_]{0,31}$`。大文字小文字を区別し、大文字小文字を無視しても重複不可。 |
| feature | 出し分ける機能や制限の ID。`^[a-z0-9][a-z0-9._-]{0,63}$`。 |
| value | feature の値。文字列で、`^[A-Za-z0-9:._-]{1,40}$`。1.9.0 で意味を持つのは `on` / `off` のみです。 |
| policy | `oxe.ring-rollout/1` 形式の JSON 文書。`revision` を持ちます。 |
| safe value | ポリシーが読み込まれていない間に使う feature の値。**fail-closed の基準**です。 |
| default rollout | ポリシーがその feature に触れていないときに使う「この Ring まで on」の指定。 |

### 1.2 1.8.0 との関係

- API は追加のみです。`SYSTEM_PLUGIN_API_MAJOR` は `1` のままです。
- どのプラグインも Ring Rollout を定義しなければ、動作は 1.8.0 と完全に同じです。
- 新しい依存関係はありません。

## 2. ポリシー文書（スキーマ `oxe.ring-rollout/1`）

```json
{
  "schema": "oxe.ring-rollout/1",
  "service": "example-service",
  "revision": 7,
  "rings": ["Private", "Experimental", "Preview", "Beta", "Master_Release"],
  "defaultRing": "Master_Release",
  "totalShards": 4,
  "shardRings": { "3": "Beta" },
  "guildRings": { "123456789012345678": "Private" },
  "features": {
    "feature.delivery": { "rollout": "Beta" },
    "feature.enhanced_delivery": { "default": "off", "rings": { "Beta": "on", "Master_Release": "on" } },
    "feature.restrict.delivery": { "default": "off", "shards": { "2": "on" }, "guilds": { "123456789012345678": "on" } }
  }
}
```

| キー | 型 | 内容 |
|---|---|---|
| `schema` | 文字列 | 必ず `"oxe.ring-rollout/1"`。 |
| `service` | 文字列 | プラグインが登録した service と一致すること。 |
| `revision` | 整数 | 0 以上の安全な整数（2^53 − 1 以下）。 |
| `rings` | 文字列の配列 | 2〜16 個。**プラグインが登録した Ring リストと同じ内容・同じ順序**であること。 |
| `defaultRing` | 文字列 | `rings` のいずれか。Guild / Shard のルールに該当しないときの Ring。 |
| `totalShards` | 整数 | 1〜65536。このポリシーが前提とする総 Shard 数。 |
| `shardRings` | オブジェクト | キーは Shard 番号（10 進、`0` 以外は先頭ゼロなし、`0 ≤ k < totalShards`）、値は Ring 名。 |
| `guildRings` | オブジェクト | キーは Guild ID（`^[0-9]{17,20}$`）、値は Ring 名。最大 5000 件。 |
| `features` | オブジェクト | 最大 256 件。キーは feature ID、値は下表の feature エントリ。 |

feature エントリに書けるキーは次の 5 つだけです（すべて省略可）。

| キー | 内容 |
|---|---|
| `default` | value。他のルールに該当しないときの値。 |
| `rollout` | Ring 名。その Ring **まで**（index が以下）を `on`、それより後ろを `off` にします。 |
| `rings` | `{ Ring 名: value }`。Ring ごとの値。 |
| `shards` | `{ Shard 番号: value }`。Shard ごとの上書き。最大 5000 件。 |
| `guilds` | `{ Guild ID: value }`。Guild ごとの上書き。最大 5000 件。 |

### 2.1 検証規則

次のいずれかに違反すると、**文書全体が拒否**されます（一部だけ採用されることはありません）。

- 未知のトップレベルキー、未知の feature エントリキー。
- `schema` / `service` の不一致、`revision` が負・非整数・安全な整数の範囲外。
- `rings` が登録済みの Ring リストと異なる（内容または順序）。`defaultRing` や各ルールが `rings` にない Ring 名を指す。
- `totalShards` が 1〜65536 の整数でない。`shardRings` / `shards` のキーが正規形でない、または `totalShards` 以上。
- `guildRings` / `guilds` のキーが Guild ID の形式でない。上書きの件数が上限を超える。
- feature ID または value が上記の形式に合わない。feature が 256 件を超える。
- **登録済みの feature** の value が `on` / `off` 以外（未登録の feature は保持されますが解釈されません）。`rev:` で始まる value は Revisable 用に予約されています（8 章）。1.9.0 では登録済み feature に使うと拒否されます。
- シリアライズ後のサイズが 262144 バイトを超える。

### 2.2 Shard ルールの適用条件

`shardRings` と feature の `shards` 上書きは、**ポリシーの `totalShards` が実行中の総 Shard 数と等しいときだけ**適用されます。異なる場合は無視されます（Shard 数を変更した後に、古い Shard 番号のルールを引き継がないため）。Guild のルールと、それ以外のルールは常に適用されます。

実行中の総 Shard 数は、接続済みの ShardManager の値を優先し、なければ設定の `totalShards` を使います。

## 3. 解決順序

コンテキストは、任意の `guildId`（スノーフレーク）と、任意の `shardId` です。`shardId` を省略して Guild を指定した場合は、Discord の式 `(guildId >> 22) % totalShards`（符号なし）で導出されます。Guild も Shard も指定しない場合は「グローバル」です。

### 3.1 Ring の解決 `ring(ctx)`

1. ポリシー未読み込み → 登録済みの `defaultRing`。
2. `guildRings[guildId]` があればそれ。
3. Shard ルールが適用され（2.2）、`shardRings[shardId]` があればそれ。
4. ポリシーの `defaultRing`。

### 3.2 feature 値の解決 `value(feature, ctx)`

`ring = ring(ctx)` とし、`idx(r)` を `rings` 内の添字とします。

1. ポリシー未読み込み → feature の **safe value**（feature が未登録なら `off`）。
2. 次の順で最初に該当したものを採用します（エントリがない場合は 3 へ）。
   1. `guilds[guildId]`
   2. `shards[shardId]`（Shard ルールが適用される場合のみ）
   3. `rings[ring]`
   4. `rollout`（`idx(ring) ≤ idx(rollout)` なら `on`、そうでなければ `off`）
   5. `default`
3. 登録済みの default rollout があれば `idx(ring) ≤ idx(defaultRollout)` で `on` / `off`、なければ safe value。

`enabled(feature, ctx)` は `value == "on"` です。

この規則は、運用側（例: Cloudflare Worker の TypeScript 実装）と共通です。両実装は同じテストベクトル `src/test/resources/ringrollout/vectors.json` を通します。

## 4. revision / confirm / stale

`apply(policy)` は次のように動きます。排他制御され、スレッドセーフです。

| 状況 | 結果 | 動作 |
|---|---|---|
| 検証に失敗、またはサイズ超過 | `REJECTED` | ログに警告。直前の有効なポリシーを維持。 |
| 現在より **高い** revision | `APPLIED` | 新ポリシーを即時有効化し、`confirmedAt` を更新、リスナーを呼ぶ。 |
| **同じ** revision で内容が同一 | `CONFIRMED` | 内容は変えず `confirmedAt` だけ更新。リスナーは呼ばない。 |
| 同じ revision で内容が異なる | `REJECTED` | ログに警告。直前のポリシーを維持。 |
| 現在より **低い** revision | `REJECTED` | ログに警告。直前のポリシーを維持。 |

- 最初のポリシーは `revision` が 0 以上であれば採用されます（現在の revision は未読み込み時 `-1`）。
- 内容の同一判定は JSON の構造比較です（キーの順序は無関係）。
- ロールバックは**より高い新 revision で、古い revision と同じ本文を書く**ことで行います。低い revision を再送しても拒否されます。
- **鮮度**: 成功した `apply`（`APPLIED` / `CONFIRMED`）ごとに `confirmedAt` が更新されます。`isStale(maxAge)` は「ポリシー未読み込み、または最後の確認から `maxAge` を超えた」ときに真です。運用側が定期的に同じ revision を再送すれば、鮮度を保てます。
- リスナー（`addListener`）は `APPLIED` のときだけ呼ばれます。リスナーの例外はログに記録され、他のリスナーや `apply` には影響しません。
- ポリシーはメモリ上だけに保持され、再起動で消えます。再起動後は運用側が再送するまで「未読み込み」（= safe value）です。

## 5. プラグイン API

パッケージは `com.ztraqto.openxross.api.rollout` です。

| 型 | 内容 |
|---|---|
| `RingRolloutDefinition(String service, List<String> rings, String defaultRing)` | service と Ring の順序。生成時に形式を検証します。 |
| `RolloutFeature(String id, String safeValue, String defaultRollout)` | feature の登録情報。`safeValue` は `on` / `off`。`defaultRollout` は Ring 名または `null`。補助: `RolloutFeature.off(id)`、`RolloutFeature.rolledOutThrough(id, ring)`。 |
| `RolloutContext` | `global()`、`guild(long)`、`shard(int)`、`of(Long guildId, Integer shardId)`。 |
| `RingRollout` | ハンドル。`service()`、`rings()`、`defaultRing()`、`registerFeature`、`apply`、`ring`、`ringForGuild`、`ringIndex`、`value`、`enabled`、`snapshot`、`isStale`、`addListener`。 |
| `RolloutApplyResult(status, revision, message)` | `APPLIED` / `CONFIRMED` / `REJECTED`。`accepted()` は `REJECTED` 以外で真。 |
| `RolloutSnapshot(service, loaded, revision, confirmedAtMillis, policyJson)` | 読み取り専用の状態。未読み込み時は `revision = -1`、`confirmedAtMillis = 0`。 |
| `@Ring` | `SlashCommand` のサブクラスに付ける注釈（5.3）。 |

`XrossPlugin` に次が追加されました。

- `protected final RingRollout defineRingRollout(RingRolloutDefinition)` — プラグインにつき 1 つ。同一定義での再呼び出しは同じハンドルを返します（冪等）。別の定義を渡すと `IllegalStateException`。
- `public final RingRollout getRingRollout()` — 未定義なら `null`。

`XrossEngine#getRingRolloutService()` は service ID ごとのハンドルを保持するエンジンサービス `RingRolloutService` を返します。ハンドルはプラグインの再読み込みをまたいで保持され、同じ Ring 構成で再定義すると同じハンドルが返ります。同じ service ID を異なる Ring 構成で定義すると `IllegalStateException` です。

### 5.1 定義と feature の登録

```java
public final class AdsPlugin extends XrossPlugin {
    private RingRollout rollout;

    @Override
    public void onLoad() {
        rollout = defineRingRollout(new RingRolloutDefinition(
                "example-service",
                List.of("Private", "Experimental", "Preview", "Beta", "Master_Release"),
                "Master_Release"));

        // 未読み込み・未記載のときは off。Beta まで展開済みなら on。
        rollout.registerFeature(RolloutFeature.rolledOutThrough("feature.delivery", "Beta"));
        // 常に明示的な指定が必要な機能（未読み込み・未記載は off）。
        rollout.registerFeature(RolloutFeature.off("feature.enhanced_delivery"));
        // 制限（restriction）も feature として扱う。off = 制限なし。
        rollout.registerFeature(RolloutFeature.off("feature.restrict.delivery"));
    }
}
```

- `registerFeature` は同一定義なら何度呼んでも構いません。同じ ID を別の定義で登録すると `IllegalStateException` です。
- `defaultRollout` に未知の Ring を指定すると `IllegalArgumentException` です。
- すでにポリシーが有効な状態で feature を登録すると、その feature の値がポリシー内で `on` / `off` 以外であれば登録は失敗します（`IllegalStateException`）。**feature の登録はポリシーを受け取る前（`onLoad` / `onEnable`）に済ませてください。**

### 5.2 ポリシーの適用と参照

```java
// 運用側から受け取った JSON（Jackson の JsonNode）を渡す。
RolloutApplyResult result = rollout.apply(policyNode);
switch (result.status()) {
    case APPLIED   -> getLogger().info("Ring Rollout revision {} applied.", result.revision());
    case CONFIRMED -> { /* 鮮度の更新のみ */ }
    case REJECTED  -> getLogger().warn("Policy rejected: {}", result.message());
}

// 参照（ブロックしない・I/O なし）
RolloutContext ctx = RolloutContext.guild(guild.getIdLong());
String ring = rollout.ring(ctx);                        // 例: "Beta"
boolean delivery = rollout.enabled("feature.delivery", ctx);
String raw = rollout.value("feature.enhanced_delivery", ctx);   // "on" / "off"

// 鮮度（5 分以上確認できていなければ止める）
boolean fresh = !rollout.isStale(Duration.ofSeconds(300));

// 変更の通知
rollout.addListener(snapshot -> refreshCaches(snapshot.revision()));
```

`snapshot()` は `policyJson` に有効なポリシーの正規 JSON を返すため、状態の報告（運用側へのステータス応答など）に使えます。

### 5.3 `@Ring`（SlashCommand のゲート）

```java
@Ring("Preview")                                   // Preview 以前（Private / Experimental / Preview）の Guild だけ
public final class AdsPreviewCommand extends SlashCommand { /* ... */ }

@Ring(value = "Beta", feature = "feature.delivery")    // ライブポリシーの feature.delivery が on の Guild だけ
public final class AdsDeliverCommand extends SlashCommand { /* ... */ }
```

- `@Ring("X")`: 解決された Ring の index が `X` の index 以下のときだけ実行されます。
- `feature` を指定した場合は `enabled(feature, ctx)` で判定します。`value` はその feature の default rollout になり、feature は safe value `off` で**自動登録**されます。
- コンテキストはインタラクションの Guild です（DM では Guild なし = グローバル）。
- 実行できない場合、利用者にはエフェメラルなシステムメッセージ `error.command-ring`（ja: 「このコマンドはこのサーバーではまだ利用できません。」、en: "This command is not available in this server yet."）が返ります。

### 5.4 失敗モード

| 状況 | 結果 |
|---|---|
| `@Ring` のコマンドを登録するとき、プラグインが Ring Rollout を定義していない | `IllegalStateException`（プラグインの読み込みが失敗）。 |
| `@Ring` が未知の Ring 名を指す | `IllegalStateException`（メッセージに既知の Ring を含む）。 |
| 実行時に解決が例外を投げる、または rollout が `null` | **拒否**（fail-closed）。警告をログに出します。 |
| ポリシー未読み込み | `@Ring("X")` は `defaultRing` の位置で判定。feature 付き `@Ring` は safe value（`off`）により拒否。 |
| 不正・古いポリシーを `apply` | `REJECTED`。直前のポリシーが有効なまま。 |
| `defineRingRollout` を別定義で再呼び出し | `IllegalStateException`。 |
| `@Ring` を付けないコマンド | 影響なし。 |

## 6. fail-closed の指針

- **safe value は「止める側」に倒してください。** 配信・導入・課金のような機能は `off`、利用制限（restriction）の feature も、未読み込みのときの扱いを意図して決めます（`off` = 制限なしになる点に注意）。
- ポリシーが読み込まれる前、または `isStale` が真の間に、危険な処理（配信、課金、Guild の導入維持など）を**続けない**ようにしてください。鮮度の許容時間（例: 300 秒）は利用側が決めます。
- 解決結果をキャッシュするなら、`addListener` で無効化してください。
- 環境変数などの上限（例: 本番配信を許可するフラグ）は、ポリシーより**強い天井**として扱い、ポリシーで天井を超えて有効化できないようにしてください。
- Shard 数を変更した場合は、運用側が `totalShards` を更新するまで Shard ルールは無視されます（2.2）。Guild ルールで必要な範囲を明示しておくと安全です。

## 7. 運用側の責任

**エンジンはポリシーを取得しません。** ネットワーク取得、認証、保存、配信のタイミングはすべて運用側とプラグインの責任です。

| 担当 | 内容 |
|---|---|
| 運用側（例: 運用コンソール + API） | ポリシー文書の作成・検証・履歴管理。revision の単調増加。ロールバックは新しい revision で行う。ポリシー本文に認証情報を含めない。 |
| プラグイン | ポリシーを（署名付きステータス応答や push 通知などで）受け取り、`rollout.apply(...)` に渡す。定期的に同じ revision を再送して鮮度を保つ。`REJECTED` を検知して運用側に報告する。 |
| エンジン | 検証、revision の扱い、解決、`@Ring` のゲート、リスナー通知。 |

推奨: 運用側とプラグインの検証実装を共通のテストベクトルで検査してください。OXE の `src/test/resources/ringrollout/vectors.json` は、解決・拒否・revision の例を含みます。

## 8. 予約: Revisable（計画中、1.9.0 では未実装）

Revisable は、機能ごとの**実装バージョン**を Shard 単位または全体で運用コンソールから選ぶための、将来の機能です（アノテーション `@Revisable`）。

- Ring Rollout の value が文字列なのは、将来 `rev:<id>` という値でバージョンを選べるようにするためです。
- `rev:` で始まる value は予約されています。1.9.0 では、登録済み feature の value に使うとポリシー全体が拒否されます。
- Revisable 自体は 1.9.0 には含まれません。

## 9. テスト

| テスト | 内容 |
|---|---|
| `core.rollout.RingRolloutEngineTest` | 共通ベクトル（解決・拒否・revision 遷移）、鮮度、リスナー、feature 登録の冪等性、Discord の Shard 式、Shard のみのコンテキスト、サイズ超過の拒否。 |
| `service.CommandServiceRingGateTest` | `@Ring` のゲート（Ring、feature、登録時の失敗、注釈なしのコマンド）。 |
