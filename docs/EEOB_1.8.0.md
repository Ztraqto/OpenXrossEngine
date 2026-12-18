# EEOB (Easy Encryption On Boot) 実装書 — OpenXrossEngine 1.8.0

## 1. 概要

EEOB は、`xross.config.json` と、`eeob_list` で指定した JSON ファイルを、**本番環境で起動した瞬間に自動で暗号化**する機能です。

- 利用者の操作は「`"eeob": true` を書いて起動するだけ」です。
- 暗号化が終わると平文ファイルは削除されます。
- 以降の起動ではメモリ上でだけ復号して使います。
- 平文の設定をもう一度置くと、次の起動で自動的に取り込み直します（更新）。

鍵は本番マシンで生成され、OS の保護機能で封印されます（Windows は DPAPI、Linux は TPM2 など）。暗号化されたファイルと鍵のフォルダを別のマシンに持ち出しても復号できません。

## 2. 使い方（最短手順）

```jsonc
// xross.config.json
{
  "eeob": true,
  "eeob_list": ["config/ztraqto-secrets.json"],
  "discord": { "token": "...", "administratorIds": ["123456789012345678"] }
}
```

1. 上記の `xross.config.json` と、`eeob_list` に書いたファイルをエンジンのフォルダに置きます。
2. いつも通り起動します。
3. 起動ログに `EEOB active` と通知が出て、平文ファイルは消えます。`eeob/` フォルダが作られます。

設定を変えたいときは、変更後の平文 `xross.config.json`（または `eeob_list` のファイル）を置いて再起動します。変更されたキー名（値は含まない）が、ログ、`eeob/audit.log`、管理者への Discord DM に通知されます。

## 3. 設定項目

| 項目 | 場所 | 内容 |
|---|---|---|
| `eeob` | `xross.config.json` | `true` で有効化します。真偽値以外はエラーです。**一度有効になると、`false` を書いても無効になりません**（6.1 を参照）。 |
| `eeob_list` | `xross.config.json` | 暗号化する JSON ファイルの相対パスの配列です（最大 64 件）。パスの規則は 6.2 を参照。`xross.config.json` 自体は常に暗号化されるので書く必要はありません。 |
| `XROSS_EEOB_KEY_FILE` | 環境変数 | 外部の鍵ファイルのパスです（Docker / Kubernetes の secret など）。中身は 32 バイトの鍵を Base64 にしたもの、または生の 32 バイトです。設定されていれば最優先で使います。 |
| `CREDENTIALS_DIRECTORY` + `xross-eeob-key` | systemd | `LoadCredentialEncrypted=xross-eeob-key:...` で渡された鍵を使います。 |
| `XROSS_EEOB_SEALER` | 環境変数（上級者向け） | 鍵の保護方式を強制します: `auto`（既定）/ `external` / `dpapi` / `systemd-tpm2` / `local-file-home` / `local-file-store`。 |

## 4. 起動時の動作

```
XrossLocalConfiguration.load()
  └─ EeobRuntime.bootConfiguration()
       ├─ eeob/state.json がない
       │    ├─ 平文 config がない            → 設定なし（1.7 と同じ）
       │    ├─ "eeob" が true でない          → 平文のまま使う（1.7 と同じ）
       │    └─ "eeob": true                   → 検証 → 鍵を生成・封印 → 暗号化 → 平文を削除
       └─ eeob/state.json がある（EEOB 有効）
            ├─ 鍵を取り出し、state の MAC と全 blob のチェックサムを検証
            │    └─ 失敗: 平文 config があれば旧ストアを隔離して作り直す／なければ起動を停止
            ├─ 平文 config や eeob_list の平文ファイルがあれば取り込む（新しい世代）
            │    └─ 中身が同じなら世代は増やさず、平文を削除するだけ
            └─ 復号した設定をメモリ上だけで返す
```

`--check-config` はドライランです。検証と復号だけを行い、何も書き込まず、何も削除しません。

## 5. 仕様

### 5.1 ディスク構成

```
<xross.config.json があるフォルダ>/
  eeob/                      （所有者のみアクセス可: POSIX は 700、Windows は所有者のみの ACL）
    state.json               認証付きメタデータ（現在の世代）
    state.prev.json          1 つ前の世代（ロールバック用）
    files/<id>.g<世代>.eeob  暗号化 blob（ファイルごと、世代ごと）
    master.dpapi / master.cred / master.key   封印された鍵（方式による）
    audit.log                監査ログ（JSON Lines、値は含まない）
    .lock                    多重起動の排他
```

### 5.2 鍵の保護方式（自動選択の優先順）

| 順位 | ID | 条件 | 保護の強さ |
|---|---|---|---|
| 1 | `external` | `XROSS_EEOB_KEY_FILE` または systemd の credential がある | 外部の管理に依存（Docker secret、`LoadCredentialEncrypted` など） |
| 2 | `dpapi` | Windows | 同じ Windows ユーザー・同じマシンでしか復号できない |
| 3 | `systemd-tpm2` | Linux で `systemd-creds` があり、`/dev/tpmrm0` を読み書きできる（`tss` グループ） | TPM に束縛され、他のマシンでは復号できない |
| 4 | `local-file-home` | 上記が使えないホスト（コンテナ以外） | ユーザープロファイル内の所有者限定ファイル。エンジンのフォルダだけを持ち出されても鍵は含まれない |
| 5 | `local-file-store` | コンテナ内で、上記がどれも使えない場合 | **弱い**（鍵と暗号文が同じ場所にある）。起動時に警告し、`XROSS_EEOB_KEY_FILE` の利用を促す |

- 封印した直後に取り出して一致を確認し、失敗したら次の方式に進みます。
- 鍵は子プロセスの標準入出力でのみ受け渡します（`systemd-creds` 使用時）。コマンドライン引数や環境変数には載せません。

### 5.3 暗号

- **マスター鍵：** 32 バイトの乱数。ストアごとに 16 バイトの `storeId` を持ちます。
- **鍵の導出：** HKDF-SHA256（salt = `storeId`）で用途ごとに分けます。
  - `oxe-eeob/v1/file`: ファイル暗号用（AES-256）
  - `oxe-eeob/v1/state`: state の MAC 用（HMAC-SHA256）
  - `oxe-eeob/v1/key-id`: 鍵の識別子（16 バイト）
- **ファイル暗号：** AES-256-GCM で、nonce は毎回 12 バイトの乱数です。
- **blob 形式：** `"OXEB" | version | algorithm | storeId | generation(u64) | nameLength(u16) | name | nonce | 暗号文+tag`
  - nonce より前がすべて GCM の追加認証データです。そのため、ファイル名の付け替え、別ストアへの移植、古い世代の差し戻しは、いずれも認証エラーになります。
- **state：** `{"format":1,"body":"<base64>","mac":"<base64>"}` の形式です。
  - MAC は body のバイト列そのものに対して計算します。
  - body には各 blob の SHA-256 が入っているので、blob 単体の差し替えも検出できます。
- **実装：** JDK 標準の `javax.crypto` だけを使っています。DPAPI の呼び出しに使う JNA（4.4.0、既存の実行時依存）以外に新しい依存はありません。

### 5.4 コミット手順（クラッシュしても設定を失わない）

1. すべての入力を検証します（JSON 構文、`eeob_list` のパス規則、サイズ上限 1 MiB）。**この段階では何も書きません。**
2. 新しい世代の blob を**新しいファイル名で**書き込みます（一時ファイル → fsync → アトミックなリネーム）。
3. 書いた blob を読み戻して復号し、元の平文と一致することを確認します。
4. `state.json` を `state.prev.json` に退避し、新しい `state.json` をアトミックに置き換えます。**ここが確定点です。**
5. 確定後に平文を削除します（ゼロで上書き → fsync → 削除）。
6. どこからも参照されなくなった古い blob を削除し、監査ログに追記します。

4 より前で落ちた場合は、古い世代と平文が残るので、次の起動でやり直せます。4 より後で落ちた場合は、新しい世代が有効です。平文が残っていても、次の起動で中身が同じと判定されて削除されます。

### 5.5 変更通知と監査

- **通知内容：** ホスト名、世代番号、鍵の保護方式、ファイルごとの種別（added / updated / removed）、変更されたキーのパス（例: `~ discord.token`、最大 40 件）。**値は一切含みません。**
- **通知先：** ログ（英語のみ）、`eeob/audit.log`、Discord DM（日英併記。エンジンの起動完了後）。
- **DM の宛先：** **前の世代の管理者と、新しい世代の管理者の両方**です（6.3 を参照）。

### 5.6 CLI

| コマンド | 動作 |
|---|---|
| `--eeob-status` | 保護方式、鍵 ID の先頭、世代、ロールバック可否、ファイル一覧を表示します（値は表示しません）。 |
| `--eeob-rollback` | 現在の世代と 1 つ前の世代を入れ替えます。もう一度実行すると元に戻ります。 |
| `--eeob-disable --confirm` | 全ファイルを平文に書き戻し、ストアと鍵を削除します。既存の平文を上書きしそうな場合は拒否します。`--confirm` がないと説明を表示して終了します（終了コード 2）。 |
| `--check-config` | ドライランです（書き込みも削除もしません）。 |

### 5.7 プラグイン API（`com.ztraqto.openxross.api.eeob.EeobFiles`）

```java
// XrossPlugin / XrossSystemPlugin の中で
Optional<JsonNode> secrets = getEeobFiles().readJson("config/ztraqto-secrets.json");
String token = secrets.orElseThrow().path("cloudflare").path("apiToken").asText();

// 型に束縛する場合
Optional<MySecrets> typed = getEeobFiles().read("config/ztraqto-secrets.json", MySecrets.class);
```

- 取得口は `XrossPlugin#getEeobFiles()`、`XrossSystemPlugin#getEeobFiles()`、`SystemPluginContext#eeobFiles()`、`XrossEngine#getEeobFiles()` です。
- **EEOB が無効なときは、ディスク上の平文ファイルを読みます。** プラグインのコードは有効・無効で同じです。
- `eeob_list` にないファイルは、ディスクから読みます（秘密でない設定ファイルにも同じ API を使えます）。
- `xross.config.json` と `eeob/` の中身は API から読めません（エンジン内部の扱い）。
- 復号した内容はディスクに書き出しません。呼び出しのたびに復号します。
- System Plugin の `onLoad()` の時点で使えます（EEOB は設定の読み込み中に動くため）。

## 6. 抜け穴への対策（採用した設計判断）

| # | 抜け穴 | 対策 |
|---|---|---|
| 6.1 | `"eeob": false` の平文を置くだけで平文運用に戻される | **一度有効になったら戻らない**ようにしました。`false` は警告を出して無視し、そのまま暗号化します。無効化は `--eeob-disable --confirm` だけです。 |
| 6.2 | `eeob_list` に `../` や絶対パスを書いて、任意のファイルを暗号化・削除させる | パスは `/` 区切りの相対パスで、各要素は `[A-Za-z0-9._-]` のみとしました。`..`、`.`、隠しファイル、`\`、`:`、ドライブ名、`eeob/` 配下、`.json` 以外は拒否します。正規化後のパスがエンジンのフォルダ外なら拒否します。対象ファイル自体がシンボリックリンクの場合と、親ディレクトリのリンクをたどった実体がフォルダ外に出る場合も拒否します。 |
| 6.3 | 攻撃者が設定を差し替え、`administratorIds` も自分に変えて通知を握りつぶす | DM の宛先を、前の世代と新しい世代の管理者の和集合にしました。 |
| 6.4 | 悪意のある差し替えに気付いても戻せない | 1 世代前を保持し、`--eeob-rollback` で即座に戻せるようにしました。 |
| 6.5 | 壊れた入力の取り込み途中で失敗し、鍵だけ残る・中途半端な状態になる | 鍵やフォルダを作る前にすべて検証し、読み戻し確認のあと確定する順序にしました（5.4 を参照）。 |
| 6.6 | blob や state の改ざん・差し戻し | GCM の追加認証データ（名前、世代、storeId）、state の HMAC、blob の SHA-256 固定で検出し、起動を停止します（fail closed）。 |
| 6.7 | OS の再インストールなどで鍵を失い、起動できなくなる | 平文を置けば、旧ストアを `eeob.quarantine-<日時>/` に隔離して自動で作り直します。平文がない場合は、手順を示すエラーで停止します。 |
| 6.8 | 秘密が環境変数や `*_FILE` に残っていて EEOB の外にある | EEOB が有効な状態でそれらから秘密を読むと、変数名ごとに 1 回警告します。優先順位は 1.7 と互換のまま変えていません。 |
| 6.9 | 2 つのプロセスが同時に取り込む | `eeob/.lock` によるファイルロックで排他します。 |
| 6.10 | ログに秘密が出る | 例外メッセージ、通知、監査ログには値を入れません。パスは表示用に切り詰め、無害化します。 |
| 6.11 | Windows で平文が他のプログラムに開かれていて削除できない | 確定後の削除失敗は起動を止めず、`PLAINTEXT WAS NOT DELETED` と強く警告します。次の起動で再度削除します。 |
| 6.12 | コンテナで鍵がコンテナ内に置かれ、作り直すと消える、または同じ場所に置かれる | コンテナを検出すると `local-file-store` を使い、弱い保護であると警告します。推奨は `XROSS_EEOB_KEY_FILE` です。 |

## 7. 脅威モデル

**守れるもの**

- 起動後のディスク上の平文（設定ファイル、`eeob_list` のファイル）
- ディスク、バックアップ、エンジンのフォルダのコピーの持ち出し（DPAPI / TPM / external の場合、そのマシン以外では復号できません）
- 誤ったコミットや共有による流出
- 暗号化済みファイルの改ざん・差し戻し（検出して起動を停止します）
- 気付かれない設定の差し替え（通知・監査・ロールバック）

**守れないもの**

- 同じ OS ユーザー、または管理者・root 権限を持つ攻撃者。エンジンが復号できるものは攻撃者も復号できます（DPAPI / TPM の仕様上、そのマシン上では開けます）。
- 平文を置いてから起動するまでの間の平文。
- 削除前にバックアップや同期ソフト（OneDrive など）が取ったコピー、SSD のウェアレベリング、スナップショット。エンジンのフォルダはバックアップ・同期の対象外にしてください。
- 実行中のメモリダンプ（ヒープダンプを含む）。

「開発者ですら解けない」は、**そのマシンの外では**という意味です。

## 8. デプロイ例

### Windows（`start-windows.bat`）

特別な設定は不要です（DPAPI）。エンジンを動かす Windows ユーザーで起動してください。別のユーザーやサービスアカウントに変えると復号できなくなります（平文を置き直せば作り直せます）。

### Lubuntu（systemd、TPM あり）

エンジンのユーザーを `tss` グループに追加すれば、`systemd-tpm2` が自動で選ばれます。

### Docker / Compose

```yaml
services:
  oxe:
    volumes:
      - ./data:/opt/ztraqto/data   # xross.config.json と eeob/ を置く、書き込み可能なボリューム
    environment:
      XROSS_EEOB_KEY_FILE: /run/secrets/xross_eeob_key
    secrets: [xross_eeob_key]
secrets:
  xross_eeob_key:
    file: ./secrets/xross_eeob_key   # head -c 32 /dev/urandom | base64 > ./secrets/xross_eeob_key
```

- `xross.config.json` があるフォルダは**書き込み可能**である必要があります（`eeob/` の作成と平文の削除のため）。
- 平文の設定を**イメージに焼き込まないでください**。

### systemd の credential（TPM がない Linux 向け、root が鍵を管理）

```ini
[Service]
LoadCredentialEncrypted=xross-eeob-key:/etc/openxross/xross-eeob-key.cred
```

## 9. 互換性

- `"eeob"` がない、または `false` で、ストアもない場合、動作は 1.7.1 と同じです。
- Plugin / System Plugin API は追加のみで、`SYSTEM_PLUGIN_API_MAJOR` は `1` のままです。
- 追加した依存は `net.java.dev.jna:jna:4.4.0` の明示だけです。1.7.1 から実行時クラスパスにあったものと同じ版で、チェックサムは登録済みです。

## 10. 制限事項と未検証の項目

- **systemd-tpm2：** 実機の TPM では未検証です（開発環境が Windows のため）。封印直後の取り出し確認に失敗すると次の方式へ自動で切り替わるため、失敗しても設定を失うことはありません。
- **Windows の ACL：** 所有者のみの ACL の設定はベストエフォートです（継承の保護までは行いません）。暗号化の安全性はこれに依存しません。
- **削除時の上書き：** SSD やコピーオンライト方式のファイルシステムでは、物理的な消去を保証できません。
- **ロールバックの範囲：** 保持するのは 1 世代だけです。`eeob/` フォルダ全体を古い状態に丸ごと戻す攻撃は、単調増加カウンタ（TPM NV など）がないため検出できません。
- **ファイル名の文字種：** `eeob_list` のファイル名は `[A-Za-z0-9._-]` に限定しています。空白や日本語のファイル名は使えません。
