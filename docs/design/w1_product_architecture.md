# W1 製品候補の構成と内部契約（Windows）

基準: Agent main `cfa7543`、Server main `98c9f87`（wire v1.3、schema 0010）、Android main `1a8125c`、RomRaider `1.1.0-NOV26-2025`（`88d9fbd`、X270と同版）。
この文書は W1-B〜E の共有契約。変えるときは統合担当がここを先に直す。Server の契約は Server リポジトリの文書が正本。

## 1. 採用した経路

```
RomRaider JVM（既存JRE）                         RomLogger アプリ（別プロセス、同じJRE）
 rrbridge.jar（-javaagent、製品モード）             romlogger-app.jar + sqlite-jdbc.jar
  データ配信 → キュー → journal/<run>.rlp ──読取──▶ JournalImporter → outbox.db → HTTPS → 製品Server
  127.0.0.1:18775（Bearer） ◀── status / catalog / apply ── RemotePlanClient ◀─ claim（2秒）─┘
```

- **製品専用の新しいレーン**を使う。理由: 旧TSV経路（`Stream`→`IncrementalTsvBridge`→`DurableSpool`→`ProductSender`）は 1行につき SQLite の開閉とコミットが3回あり、422/409 の1件で全送信が止まり、入れ子JSON（claim）を読めず、旧TSVに割当・取得元・定義指紋が入らない。旧 production レーン（RLJ1/RLC2 等）の未証明ゲートは**解除しない**し使わない。旧コード・旧データは変更も再送もしない。
- SQLite はRomRaiderのJVMへ入れない（従来の決定どおり）。
- 製品モードは `-Dromlogger.data=<dir>` があるときだけ。無ければ従来のPoC動作のまま。製品モードでは PoC の `Stream`、inbox/outbox、18765 を起動しない。

## 2. ディレクトリ

`<data>` = `%LOCALAPPDATA%\RomLogger`（`-Dromlogger.data` で変更可。試験は必ず別の場所）

| パス | 書く側 | 内容 |
| --- | --- | --- |
| `config.properties` | アプリ | `romraider.dir`、`agent.port`（18775）、`remote.enabled`（既定 false）、`gzip.enabled`（既定 true。`false` で計測データの圧縮を止める） |
| `control.token` | アプリ | エージェントAPI用の乱数（起動前に作る） |
| `binding.properties` | アプリ | 現在の割当: `server`,`device_id`,`vehicle_id`,`vehicle_name`,`ecu_ids`（カンマ区切り、許可済みECU ID）。**秘密は入れない**。原子的に置換 |
| `bindings/<device_id>/credential` | アプリ | 端末トークン（Windows: DPAPI CurrentUser、それ以外: 0600） |
| `bindings/<device_id>/journal/<run_id>.rlp` | エージェントのみ | 計測原本。追記のみ、削除しない |
| `bindings/<device_id>/writer.lock` | エージェント | 単一Writer（FileLock） |
| `bindings/<device_id>/outbox.db` | アプリ | 取込位置、未送信・ACK・隔離 |
| `bindings/<device_id>/commands.db` | アプリ | 遠隔計画の実行台帳と未送達report |
| `profiles/` | エージェント | 計画から生成したXMLと、切替前の退避 |
| `logs/` | 両方 | 上限付きログ。トークン・コードを書かない |

再登録すると device_id が変わるので別ディレクトリになる。旧割当の未送信は旧ディレクトリに残り、新しい割当では送らない。

## 3. 計測原本（RLP1）

UTF-8、LF、タブ区切り。JSONは最終列で、タブ・改行はエスケープ済み。1 run = 1ファイル。fsync 済みの長さより後の書きかけは書込失敗時に切り戻す（`Stream.appendDurably` を使う）。末尾にLFの無い行は取り込まない。

```
H  1  run_id  device_id  vehicle_id  started_at  agent_version  source_kind  ecu_id|-
P  profile_revision_id  <wire v1 の profile-revisions 本文>
R  record_id  kind  segment_id|-  sequence|-  profile_revision_id|-  captured_at  source_kind  <wire v1 の record 本文>
```

- run: ロギング開始後の最初のサンプルで開始。ロギング停止・割当変更・エージェント終了で終わる。sequence は run 内で 0 から。
- segment: 項目ID・名称・単位の組が変わるたびに新しい segment と profile_revision_id（UUIDv4）。再接続だけでは変えない。
- 切替の境目: RomRaider は項目を1つずつ登録・解除し、変換単位も途中で変わる。組の変化を検出したら、画面処理が終わった時点で要求を出し直させ、それまでに作られた応答と次の2件は記録せず、`gap` `profile_transition`（`skipped_samples`）を残す。計画適用中は期待した組になるまで記録しない。
- 値: 有限値のみ。NaN/Inf は項目を省く（0や直前値で埋めない）。全項目が欠けたら観測を作らず件数を gap に入れる。外部センサー（EXTERNAL）は契約上 `ecu` と書けないため対象外とし、event に ID を残す。
- source_kind: 既定 `ecu`。`-Dromlogger.source=synthetic`（試験用）か自己試験のときだけ `synthetic`。逆方向の指定は無い。
- 壊れた応答: RomRaider は高速ポーリング中にチェックサム等が合わない応答を受けると、ログだけ残して**直前の値を新しい時刻で再配信する**（`J2534ConnectionISO9141` 等の `Bad Data response`）。ログを監視し、その周期の1件は記録せず `gap` `bad_frame` に数える。監視を付けられないときは記録を始めない。
- キューあふれ: `gap` `queue_overflow`（件数）。書込失敗中は保持して再試行し、status に出す。処理中の例外は `processing_error`。
- 原本が外部から消された・短くされたときは、その run だけを終え、失った件数を次の run の `gap` `journal_lost` に残して続ける。
- RomRaider の変換器は NaN/Inf を 0.0 にする。式が非有限になり得る項目（変数での割り算、log、pow、剰余など）の 0.0 は「値なし」とする。float 型の生データ自体が NaN の場合と、別の項目から計算する派生項目は見分けられない（既知の限界）。
- 定義の指紋は RomRaider が読み込んだ時点のもの。読込後にファイルが変わったら、読み直されるまで `unknown` とし、catalog は 503 を返す。
- ECU ID が `ecu_ids` に無く、`ecu_ids` が空でないときは記録しない（`blocked`/`ecu_mismatch`）。空なら記録し、アプリが最初に始まった実ECU runの ID を固定する。固定後、許可していない ECU の run はアプリも取り込まない。

## 4. エージェントAPI（127.0.0.1 のみ、全要求に `Authorization: Bearer <control.token>`）

`Host` が loopback 以外、または `Origin` 付きは 403。本文は 64KiB まで。

- `GET /v1/status`
  `{agent_version,time,ready,logging,logger_state,ecu_id,source_kind,link_error_count,selected:[{id,unit}],recording:{state:"idle|recording|blocked",reason,device_id,run_id,segment_id,profile_revision_id,last_observed_at,recent_hz,drop_count,queue,last_fsync_at,last_error},remote_apply_in_progress}`
  logger_state は wire IF-003 の値。reason: `no_binding|vehicle_changed|ecu_mismatch|writer_locked|write_error|null`
- `GET /v1/catalog` → `{definition_fingerprint,logger_version,ecu_id,ecu_initialized,parameters:[{id,name,unit,units:[..],type:"parameter|switch"}]}`
- `POST /v1/apply` `{command_id,plan_revision_id,expires_at,parameters:[{id,unit}]}`
  → 202 `{result:"accepted"}`／同じ command_id は再実行せず 200 `{result:"duplicate"}`／拒否は 409 `{result:"rejected",reason}`。
  reason: `not_logging|busy|expired|too_many_parameters|unknown_parameter|unknown_unit|no_binding|not_recording`。形式不正は 400、本文の上限超過は 413
- `GET /v1/apply/<command_id>` → `{command_id,state:"applying|applied|verified|failed",reason,profile_revision_id,segment_id,first_observation_at,rate_hz,reverted}`、知らないIDは 404（＝再起動後は結果不明）
- `POST /v1/selftest` `{count,hz}` → 合成runを1本作る（ロギング中は 409）

apply の順序: 検査（EDT上の現在の一覧と照合、最大20項目）→ 現在の選択を退避 → XML生成・読込 → 期待した組の最初の観測を fsync（`applied`、8秒以内。無ければ退避へ戻して `failed` `no_observation`）→ 10秒間の取得速度 2Hz 以上（既存ガードと同じ値、無効化不可）で `verified`、下回れば戻して `failed` `rate_too_low`（その間の観測を保存できていなければ `not_recorded`）。読込の直前に期限をもう一度確かめ、過ぎていれば変更せず `expired`、10秒以上遅れた依頼は `apply_delayed`。ほかに `load_failed`、`internal_error`。途中で利用者が項目を変えた・停止したら、利用者の操作を優先し戻さず `failed` `local_override`。CSV記録中は `switch_profile` と同じ手順で区切る。

## 5. アプリのクラス分担

`net.neristal.rrbridge.common.Json`（両jar）、`app.WireClient`、`app.Binding` は作成済み。

- W1-B（`net.neristal.rrbridge`）: `ProductAgent`（起動・API）、`ProductRecorder`、`ProductCatalog`、`ProductApply`、`Agent.premain` の分岐、`LinkMonitor` の通知先。
- W1-C（`net.neristal.rrbridge.app`）: `AppPaths`、`AppConfig`、`SecretStore`、`BindingStore`、`Enrollment`、`Outbox`、`JournalImporter`、`Delivery`、`StatusReporter`、`CapabilityPublisher`、`Launcher`、`Main`（CLI）、`MainWindow`（Swing）。
- W1-D（`net.neristal.rrbridge.app.remote`）: `CommandJournal`、`RemotePlanClient`、`PlanPolicy`。境界:

```java
public final class RemotePlanClient implements AutoCloseable {
  public interface Gate {              // C が実装
    boolean remoteEnabled();           // 利用者の設定。既定 false
    boolean suspendRemote();           // suspend_ai_changes 受領時。設定を false にして保存。保存できたら true
    boolean profileRegistered(String profileRevisionId); // outbox で Server 登録確認済みか
  }
  public RemotePlanClient(Binding b, WireClient server, WireClient agent, Gate gate, java.io.File commandsDb) throws Exception;
  public long pollOnce() throws Exception;      // 次に呼ぶまでのミリ秒を返す（通常2000、失敗時は指数で最大60000、Retry-After優先）
  public java.util.Map<String,Object> status(); // 画面用: last_poll_at,last_result,last_command{id,plan_revision_id,state,reason,updated_at},pending_reports,unknown[]
  public void acknowledgeUnknown(String commandId) throws Exception;
  public void close();
}
```

- W1-E: `scripts/product/`（ビルド・配布）、`packaging/`（bat、説明書、ライセンス）、`.github/workflows/w1-product.yml`、`tests/w1/`（隔離Server結合）。

## 6. 送信の規則

- profile 登録 → その観測。1バッチ1run、128件・256KiB以下。3回は古い順、4回目は最新runから（片寄り防止）。
- ACKは全項目一致のときだけ確定。不一致・2xx以外は未送信のまま。
- 408/429/5xx・通信断: 指数バックオフ（2秒〜120秒、Retry-After優先）。
- 401、403 `DEVICE_SCOPE`: 送信を止めて「再登録が必要」を表示。記録は続く。データは消さない。5分ごとに状態報告だけを試し、通れば再開する。ほかの403（中継機器など）は通信断と同じ扱い。
- 413: 分割。409/422: 二分して問題の1件だけ隔離（本文は保持）し、残りを送る。1件も通らないときは Server 側の不具合を疑い、同じ拒否が10回続くまで隔離しない。隔離したものは `requeue` で戻せる。profile の 409/422 はその profile の観測ごと隔離。
- gzip（wire v1 §4.6、Issue #122）: 計測データだけ。非圧縮から始め、応答ヘッダー `Accept-Encoding: gzip` を見たら次から圧縮する。直近の応答に印が無ければ、200 でも次から非圧縮へ戻す（通信断と 5xx では変えない）。状態はメモリーだけに持ち、再起動・再登録で非圧縮へ戻る。1回に送る量は圧縮前で数え、圧縮しても増やさない。
  - 圧縮した要求への 400/413/415/422 に印（上のヘッダー）が無ければ、対応前の版へ戻った Server か中継機器の応答とみなす。分割・隔離より先に判定し、同じ本文を非圧縮で1回だけ送り直す。続けて3回起きたら再起動まで圧縮しない。
  - 印のある 400 `INVALID_CONTENT_ENCODING` と 415 も送り直し、再起動まで圧縮しない。ほかの応答の扱いは非圧縮と同じ。
- 遠隔計画のポーリングは送信と別スレッド。

## 7. 共通の決まり

- Java 8 API のみ、`--release 8`。追加依存は sqlite-jdbc 3.46.1.3（pin済み）だけ。RomRaider の jar は再配布しない。
- Server の計画配送は `plan_delivery_mode='simulated'` の端末と有効化フラグが必要（Server の仕様。名前は「模擬」だが、[停車受入手順](https://github.com/RomLogger-Project/RomLogger-Server/blob/main/docs/ops/m3_field_acceptance_remote_plan.md)では「配送を許可した端末」の意味）。アプリ側も既定OFF。両方の有効化は W2 で所有者が行う。
- 遠隔計画は claim から30秒（Server の lease）以内に適用を始められなければ `rejected` `lease_expired_before_apply`。承認の取消しは lease 中の要求に届かないため。30秒以内の取消しは端末では分からない。
- 適用依頼の前にアプリが終わった計画は `rejected` `interrupted_before_apply`（何も変えていない）。依頼後に分からなくなったものは `unknown` とし、自動で再実行しない。
- 計測中（logging）の再登録は断る。アプリが状態を取得できず通してしまっても、エージェントは計測を始め直すまで別の車両へ記録しない（`vehicle_changed`）。
- `rate_hz` は RomRaider では項目別に指定できない。受け付けるが目安として扱い、実測値を report の `result_reason` に書く。GNSS/IMU 項目を含む計画は拒否する。
- capability は `verified_readable` を実ECUの記録がある項目だけに付ける。合成では付けない。
- 秘密（トークン、ペアリングコード、control.token）をログ・例外・画面・引数・CI出力へ出さない。
