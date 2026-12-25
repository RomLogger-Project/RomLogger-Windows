# 07. 作業履歴（時系列）

方針: 消さずに追記する。失敗・回り道も残す（同じ失敗を繰り返さないため）。

---

## 2026-12-25：3リポジトリの名前を RomLogger に統一

- ユーザーの決定で、このリポジトリを `RomRaider_agent` から `RomLogger-Windows` に改名した。同じ日に Server（`zawa356/RomRaiderServer`）を `RomLogger-Project/RomLogger-Server` へ、Android（`zawa356/RomLogger_AndroidApp`）を `RomLogger-Project/RomLogger-Android` へ移管・改名した（Ubuntu Lab の gh）。
- CI の Server の取得先、配布物に入る URL、今も使う文書のリンクを新しい所有者と名前に直した。固定しているコミットは変えていない。過去の記録と、`integrated_readiness_v1.schema.json` の `$id` などの識別子はそのまま。`rrbridge.jar` や Java パッケージの名前も変えていない。

## 2026-12-25：リポジトリを組織へ移管

- ユーザーの依頼で `zawa356/RomRaider_agent` を `RomLogger-Project/RomRaider_agent` へ移した（Ubuntu Lab の gh、GitHub の transfer API）。リポジトリID、公開設定、`main`（`7186360`）、22ブランチ、open の PR 3件と Issue 12件は移管の前後で一致。旧URLからの `git ls-remote` も同じ SHA を返した。
- 配布物に入る URL と、今も使う文書のリンクを新しい URL に直した。過去の記録のリンクは GitHub の転送に任せ、`integrated_readiness_v1.schema.json` の `$id` は識別子なので変えていない。
- Server と Android は未移管（ユーザーが区切りのよいところで移す）。CI の Server の取得先 `zawa356/RomRaiderServer`（`w1-product.yml`、`product-v1-real-server-e2e.yml`）は、Server を移した後に直す。

## 2026-10-13：Phase 2.1-D2b-2c-4b-2d-2a（ライブ原本読み取り専用診断、製品経路未接続）

- LiveJournalReadProbeをJava8 FileChannel.READ専用で実装。writerのlockを奪わずCRC/sequence/UTF8、容量、部分header/bodyや原本変更を検出。COMPLETEは観測結果であり**fsync済みの証明ではない**。
- JournalIdentityPrototype.readExistingを追加し、probe/Scanner/製品journal importerが空原本のID sidecarを勝手に新規発行しないよう変更。writer従来open互換維持。
- CloudPCで既存journal/handoff75＋新reader24、製品SQLite/receipt344＝計**443件PASS**。160行writerと最大320回readerの同時検査を5回反復PASS。
- [Agent PR #25](https://github.com/zawa356/RomRaider_agent/pull/25)で[最終journal CI #38401119395](https://github.com/zawa356/RomRaider_agent/actions/runs/38401119395)、[製品v1 CI #38401119457](https://github.com/zawa356/RomRaider_agent/actions/runs/38401119457) が両OS PASS。Windowsではライブ試験をBLOCKEDと明記したまま、閉鎖後の安全な読取のみPASS。本物のServer E2EはGitHub ActionsでSKIPPED。
- 初回PR Windows CIでmandatory FileLockによりwriter保有中のFileChannel.readが拒否されることを確認。Linuxライブ読取とのOS差を明示し、Windowsは既知BLOCKEDとして診断試験を更新した。実ECU・Zulu8 32bit・電源断、製品SQLite/Server ACKのライブ動作は未実施。次はlock分離・watermark設計。[詳細](phase_2_1_d2b_2c_4b_2d_2a_live_readonly_probe.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4b-2d-1（offline Workerと持続停止・監視状態のread-only化）

- CloudPC独立cloneで`--journal-once` Worker、原本preflight、SQLite持続`INGRESS_REVIEW_REQUIRED`を実装。既定TSV経路は不変更。writerと並列の`--journal-foreground`は安全ゲートを満たさず非対応とした。
- Reader側でsidecarを自動発行せず、UUID／パスの継続性、他ファイル混在、元journalとwriterロック等を確認。故障時は未ACK原本を保持し旧TSV Workerからも同DBを送信しない。read-only状態CLIは0/5/6のexit codeを区別。
- CloudPC Java8互換、SQLite/receipt344＋journal/handoff75＝419合成チェックPASS。うち追加60件（Scanner25・Worker別JVM23・Status別JVM12）。
- 専用CloudPC PostgreSQL16使い捨てDBで最新Agentの旧TSV3+旧journal3+新Worker1＝合成7 records/3 profiles、重複0、profile/batch ACKとfresh SQLite再送を実HTTP/実SQLでPASS。
- Agent [PR #24](https://github.com/zawa356/RomRaider_agent/pull/24)で[Windows/Linux CI #38391573311](https://github.com/zawa356/RomRaider_agent/actions/runs/38391573311)の実SQLiteジョブPASS。[real-server-e2e #38391572993](https://github.com/zawa356/RomRaider_agent/actions/runs/38391572993)は安全ゲートPASSだが実ServerステップSKIPPED。CloudPCのreal E2Eと明確に区別。
- 本番Worker自動設定・走行中Logger/ECU/X270・32bit Windows、物理電源断、容量逼迫の耐性試験は未実施。[設計/試験](phase_2_1_d2b_2c_4b_2d_1_offline_worker.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4b-2c（最新Agent→隔離実FastAPI/PostgreSQL16）

- CloudPCのjr2twt専用cloneに現行mainのAgentとServerを取得。公式PostgreSQL16/libpqパッケージを専用作業ディレクトリへ展開、127.0.0.1:25432の新しい使い捨てDBだけで動作。Python Server依存は専用venvに導入、Ubuntu python3.12-venvを開発用インストール。Caddy/MCP・運用DBには非接触。
- 新規`JournalServerE2E`は原本journal→製品v1 SQLite→FastAPI/Postgres実ACKと、別SQLiteからのduplicate-only再送を実証。従来TSV E2Eと合わせて実DB上で合成record6件/profile2件/重複0件をSQL確認。安全ガード6件拒否試験PASS、既存359件回帰PASS。
- 誤接続回避のため本体スクリプトに明示opt-in/localhost/専用DB名/URLのhost上書き禁止を追加。GitHub ActionsはServer読取secret欠落時に本E2EをSKIPPEDのままとし、ガード試験だけ常時起動する。
- [Agent PR #23](https://github.com/zawa356/RomRaider_agent/pull/23)で[製品v1 PR CI #38387493290](https://github.com/zawa356/RomRaider_agent/actions/runs/38387493290)は両OS PASS、[E2Eゲート #38387493427](https://github.com/zawa356/RomRaider_agent/actions/runs/38387493427)は安全負試験PASS・実ServerステップSKIPPED。CloudPC実E2Eの証跡とは区別して記録。
- 現行Logger/運用Worker/X270/実ECU/本番Serverへの接続はしていない。物理電源断・Win32bit/走行中動作の保証はない。[設計・試験記録](phase_2_1_d2b_2c_4b_2c_real_postgres_e2e.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4b-2b（journal原本の製品v1変換と二重取込排他）

- CloudPC `jr2twt`の独立Git cloneで旧TSVの`apply(M/S/E)`を共有した明示journal取込を実装。製品v1の実SQLite profile/record、journal cursor CAS、sessionごとの旧TSV/journal排他を追加し、旧全件TSV importerも同じガードを使う。
- 改変後CRCを再計算した原本、journalパス変更、旧バージョン由来のclaimのないrun、2経路混在をfail closed。製品SQLiteレコード保存後cursor前に別JVMを`Runtime.halt(79)`で終了し再実行しても重複しないことを確認。
- CloudPCで既存・新規のJava8互換合成／実SQLite **284+75=359件PASS**。試験追加で原本が1件増えたにもかかわらず期待件数を更新しておらず、一度FAIL。テスト期待値を直して全件再検証。
- 自動計測経路・実ECU・本番Serverは一切変更していない。最新Agent実PostgreSQL E2E、電源断、X270 32bit、ディスクフルはNOT RUN。[設計・故障試験](phase_2_1_d2b_2c_4b_2b_journal_to_product.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4b-2a（source UUID永続化・実SQLite原子受領）

- CloudPCのjr2twt専用cloneで実装・コンパイル・障害系試験。journal側UUID/CRCを別sidecarに一度のみ保存、破損／欠落はfail closed。
- 実SQLite（別`proto_ingress_*`テーブル）へ原本とcursorを同一transactionでcommit。新規22チェック＋既存journal/handoff75チェック＋製品v1回帰PASS。別JVMのcommit直後停止と再起動でも重複を増やさないことを確認。
- [Agent PR #20](https://github.com/zawa356/RomRaider_agent/pull/20) mainマージSHA `28f3cb33da038a57442e3234a9c311046a51879d`。[PR CI #38381013007](https://github.com/zawa356/RomRaider_agent/actions/runs/38381013007)と[main CI #38381208274](https://github.com/zawa356/RomRaider_agent/actions/runs/38381208274)のWindows/Linux両ジョブ成功。
- 初回試験fixtureは破損CRC文字を固定の0にしたため、元が0の場合に失敗。元と異なる文字へ必ず変更するよう直して再試験成功。
- 製品v1観測レコードへの変換、正式なServer ACK、電源断やX270実車試験は**一切未実施**。[仕様とゲート](phase_2_1_d2b_2c_4b_2a_sqlite_receipts.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4b-1（独立handoffと再生IDの合成検証）

- `IngressHandoffPrototype`で非ブロッキングのメモリ受理とworker側の同期fsyncを切り分けた。writer待ち／故障後のin-flight維持／明示復旧／quota時停止を検証。
- 外部の不変journal UUIDとsequenceから安定IDを生成、テスト専用Mapで同一IDの再送重複を模擬。**実SQLite接続での保証ではない**。
- CloudPCで既存34件＋追加41件のJava8互換合成75チェックPASS。UI/ECU/本番Caddy/MCPに変更なし。
- 未fsyncメモリは再起動時に喪失し得る。sourceUuid永続化、実SQLite outbox接続、永続cursor、実車32bit・物理電源断は後続フェーズへ保留。
- [4b-1設計記録](phase_2_1_d2b_2c_4b_1_handoff_contract.md)。

## 2026-10-13：Phase 2.1-D2b-2c-4a（独立した前段journalの安全性検証）

- `prototype.ingress.IngressJournalPrototype` を独立試作として追加。既存PoCのTSV writerやLogger callbackへ組み込まず、length/sequence/CRC付きUTF-8フレームを同期fsyncで保存。
- 意図的に別JVMを異常終了させてfsync済み原文が再読込できること、tail破損やquota制限に対してfail closedで原本を自動削除しないことを検証。CloudPC Java8互換34チェック、Windows/Linux GitHub Actions両ジョブPASS。
- 直接ECU callbackでfsyncするとデータ取得性能と安全性を損なう可能性があるため禁止。実車の電源断試験、X270 32bit、最新Agent real Server E2E、本番配備は未実施。既存outboxとの統合は次工程に残す。
- [独立PoC詳細](phase_2_1_d2b_2c_4a_ingress_journal_prototype.md)。

## 2026-10-13：Phase 2.1-D2b-2c-3（writer障害の観測・飽和復旧試験）

- writerがfsyncしていない行を`writerPendingLines`として可視化し、`queue`との合計`memoryBufferedLines`、失敗回数、最終fsync／失敗時刻、劣化フラグをPoC status JSONに追加。インターフェース文書C4.1を更新。
- CloudPC上でwriter専用パスを人工的に書き込み不能にし、195904行をメモリに滞留させ、過剰10件だけをdropしたうえでwriterを復旧。受理済み全行、M/E行、欠損証跡の永続化を合成44チェックで確認。VPSの実ディスクを満杯にする操作なし。
- 最初の合成試験は`lastWriterFsyncAtMs`に過去の成功時刻が残ることをテストが誤解し失敗。実装の意味を修正せず期待値を正してPASS。
- 重大制約として長時間I/O停止と電源断下での無欠損保証は依然存在しない。実車・本番配備なし。

## 2026-10-13：Phase 2.1-D2b-2c-2（64KiB writerバッチ・失敗復旧）

- 既存PoCのTSV writerが2,400サンプルを行単位で繰り返し書く処理を64KiB固定のチャンク書込に変更。短い行はまとめ、長大行は直接書込。TSVのバイト列／LFは維持
- 書き込み途中でIOExceptionを発生させた合成試験で元のファイル長へrollbackし、同じ行を再試行して重複／欠落がないことを確認。不正な行でRuntimeExceptionが発生した場合もrollbackする
- CloudPCの隔離cloneで実`Stream.java`をJava8対象にビルドし31チェックPASS。GitHub Actions [run #38369405259](https://github.com/zawa356/RomRaider_agent/actions/runs/38369405259)はWindows/Linux両ジョブPASS
- 初回 [run #38369266614](https://github.com/zawa356/RomRaider_agent/actions/runs/38369266614)はLF文字エスケープのコンパイルミスで失敗、修正後にPASS
- 依然としてメモリqueueは有限。長期間のI/O停止、disk-full、物理電源断、X270実車について無欠損とは判断しない。Caddy/MCP・車両・本番環境は未変更

## 2026-10-13：Phase 2.1-D2b-2c-1（メタデータ予約領域）

- [Agent PR #15](https://github.com/zawa356/RomRaider_agent/pull/15) で、S行の占有を最大195904行に制限してM/Eイベントのために4096行の余地を確保。定義やhealthイベントまで完全保証するわけではない
- [main CI #38367748133](https://github.com/zawa356/RomRaider_agent/actions/runs/38367748133) Linux/Windows PASS。電源断前のメモリにあるデータは未保全

## 2026-10-13：Phase 2.1-D2b-2a 旧TSV原本の書き込み・保持安全化

- 旧PoC writerがQueueから取り出した後にIOExceptionで原文を失う問題を、fsync成功まで同じバッチを保持・再試行する方式へ修正
- 旧Receiverの`.sent`のみを根拠に削除する処理を停止。製品Server ACKは独立しており、元TSVの未取込削除は禁じる
- キュー満杯時の観測欠損は復元不能。後続`queue_overflow`イベントと`linesDropped`で**検知した数を明示**
- RomRaiderコンパイル用テスト専用stubを作り、Windows/Linuxで`Stream.java`本体の障害注入試験を実行（各19件PASS）
- 実車の電源断・Zulu 8 32bit・新旧send並走・fresh/backlog公平性と容量逼迫は未検証。詳細は[Phase台帳](product_v1_implementation_progress.md)

---

## 2026-10-13：製品版 Phase 2.1-D2b-1（永続送信backoff／旧TSV監視）

- SQLiteにretry期限／回数／要調査停止を永続化し、認証・契約エラーの自動再送を禁止。明示起動の別JVM Workerに限り読み取り専用旧TSV監視とServerへのHTTP送信を実行
- 実際の別Javaプロセスで定義→送信→ACK再送防止→既読TSV消失時停止を合成HTTPで試験。Windows/Linuxで各208項目PASS
- 既存PoCのwriterはqueueから取り出した後の書き込み失敗で行を失い得ること、送信済みTSVを旧ACKに基づき自動削除することをコードで確認。D2b-2に未解決の重大リスクとして記録
- 詳細：[送信Worker・欠損リスク](product_v1_delivery_worker.md)と[Phase台帳](product_v1_implementation_progress.md)

---

## 2026-10-13：製品版 Phase 2.1-D1 増分TSVと故障復旧

- 旧TSVの全行再走査を廃止するため、永続offset・行番号・定義snapshotのSQLite CAS台帳を追加。完結済み行だけ進める。
- 保存直後／cursor更新前クラッシュを合成注入し、レコード再処理でデータ重複も欠落も無いことをWindows/Linux実SQLiteで検証。失敗CIの試験fixture修正も作業台帳に残す。
- [増分取り込み詳細](product_v1_incremental_import.md)と[Phase進捗](product_v1_implementation_progress.md)を参照。
- 実車自動有効化、旧PoC安全ガード変更は行わない。

---

## 2026-10-13：Windows main CI Maven 403への修正

- [main CI #38339774312](https://github.com/zawa356/RomRaider_agent/actions/runs/38339774312)はWindows runnerがテスト用SQLite JDBC JARのHTTP取得中に403を受けて失敗（テストは未実行）。Linuxは成功。
- Maven Central 公式URLの再試行／代替ドメイン／JARの破損検査／GitHub Actions依存キャッシュを追加。修正コミットと修正後のCIを正本に追記する。

---

## 2026-10-13：製品版Phase 2.1-C1 PoC TSV→v1取込／E2E準備

- PoCの`Stream.java`内部のQueue/TSV writerとServer v1の送信契約が違うため、Logger callbackにI/Oを足さず**TSVの読み取り専用インポーター**を追加。
- 安定IDでM/S/E行をv1のprofile/observation/eventへ変換してSQLiteに追加。同じ旧TSVの繰り返し取込、切れた行、再起動をWindows/Linux合成テストへ追加。
- 本物のServer PostgreSQLへ送るE2E試験を用意したが、Private→Privateを読むCI credentialが未設定で実行できていない。**モックCI成功とE2E実行を区別**。
- 経緯と未解決：[Phase履歴](product_v1_implementation_progress.md)。

---

## 2026-10-13：製品版Phase 2.1-B HTTP送信クライアント（実装中）

- Phase 2.1-AのSQLite outboxに、Java8単体のHTTPS／JSON送信クライアントとServer v1の完全ACK照合を追加。
- ローカルHTTPモックで実SQLiteからProfile先行PUT→計測POST、接続失敗／401／503、偽ACK、commit後ACK喪失の再送を再現。
- 既存PoCのLogger/Streamを変更せず、今回のCIを本物のPostgreSQLに対するE2E成功と混同しない。
- 参照：[製品HTTP通信実装の範囲](product_v1_http_transport.md)、[Phase実装履歴](product_v1_implementation_progress.md)。

---

## 2026-10-13：製品版Phase 2.1-A SQLiteスプール（実装中）

- RomRaiderServerのPhase 1.2-A/Bで受信側のPostgreSQL原子的ACK・通信契約CIが通過したことを前提に、Agent側のdurable spoolに着手。
- PoCの`Stream.java`を直接製品用に置換すると安全ガード・旧転送に影響するため、新Javaパッケージ`net.neristal.rrbridge.product.v1`へ分離。
- SQLiteのWAL／FULL同期、record ID・run sequence衝突検出、profile定義ACK待ち、未ACK保持、バッチ単位の受信確認を実装。
- JDK17の`--release 8`でJava8互換バイトコードを生成し、Linux/WindowsでSQLite実DB試験を実行。実車・K-Line・Zulu 8 32-bitは未検証。
- 詳細：[`product_v1_implementation_progress.md`](product_v1_implementation_progress.md)とGitコミット／PRを参照。

---

## フェーズ0: ChatGPT での検討（〜2026-10-10）

出典: 引継ぎ資料 §10（`docs/handoff/`）。この期間の作業はChatGPT上の会話で、実機での実行結果はほとんど残っていない。

1. **初回の要望**: RomRaiderの手動設定・ログ取得項目設定をMCP化したい → XMLプロファイル操作で一部実現できると調査。
2. **目標の拡張**: ユーザーがB案（RomRaider全体の操作）を最終目標に指定。運転中に ログ分割 → 解析 → 次の項目選定 → 再計測 を自律化したい。CSV解析も必須。
3. **遠隔化**: ユーザーはChatGPT Desktop＋WorkでローカルstdioのMCPが動くことを確認済み。ただしWorkの使用量が厳しいため、Remote MCPやCloudflare Tunnelも候補に。
4. **LLM利用料の制約**: 通信回線は使える前提、API従量課金は避けたい。Claude Code／Codex／Work／Coworkはサブスク枠が厳しい。通常のチャットに拡張機能でトリガーを送る案を検討。
5. **データ構造案**: ユーザー案「CSV完了 → Python ETL → SQLite → 定期的にGitHubへPush → チャットのGitHub連携から検索」。GitHubはSQLを実行できず、SQLiteバイナリの頻繁なPushはリポジトリ肥大化と競合を招くため、GitHubはサマリー・ソース・レポート向きと整理。
6. **VPC（実際はVPS）DB案**: ユーザーからMySQL/MariaDBを立てる案。リアルタイム保存とRemote MCPによるSQL照会、車載側からキューを取りに行く方式を候補に追加。
7. **Chrome拡張案**: ユーザーが「5分間隔でチャットに自動送信」を提案。技術的には可能だが、規約・DOM依存・制限のため未採用。
8. **音声案**: ユーザーがAndroidのChatGPT Liveで走行中に音声＋MCPを使う案を提案。自作MCPへの対応と承認フローは要実機検証。
9. **構成整理**: 車載X270（RomRaider＋Adapter＋Supervisor＋ETL）／VPC（Telemetry API＋MariaDB＋MCP）／AIクライアント（チャット・Live）の3層を有力案に。最大の課題は「サブスクの通常チャットを使った自律的なLLM起動」。
10. **2026-10-10**: 引継ぎ資料をChatGPTのLibraryに保存し、別チャットから参照・編集できるようにした。
11. ChatGPT時代に公開GitHubの `RomRaider/RomRaider`（`1.1.0-NOV26-2025`）のソースを調査し、`UserProfileHandler`、`UserProfileImpl`、`UserProfileLoaderImpl`、`ReloadProfileAction`、`LoadProfileAction`、`EcuLogger`（`startLogging`/`stopLogging`/`restartLogging`/`getCurrentProfile`/`loadUserProfile`）、`FileUpdateHandlerImpl`、`FileLoggerImpl` を確認していた。この時点では「外部プログラムから自動実行するAPIの存在は未確認」。

その他（ダウンロードフォルダのファイル名から）: 2026-09-13〜09-21に `OpenPort_X270_*` という名前の検討資料（Online Operation Proposal／Review、Claude Review Response、Cowork作業指示書、Work版作業指示書、AI引継資料詳細版）が作られている。内容は未確認。2026-09-21に実車で計測を行っている（`05_environment.md` §5）。

---

## フェーズ1: Claude Cowork へ移行、現状調査（2026-10-12 11:38〜11:52）

- 11:38 ユーザーが引継ぎ資料（2026-10-10版）をClaudeのプロジェクト「【RomLogger】AI連携」に添付。
- ユーザー発言: 「ChatGPTのワークモードが調子悪いので、このままCoworkで進めたい。今RomRaiderを起動しているので、自動化ができるかどうかの検証を進めたい」。
- X270にリモート接続。`C:\Users\zawa\.RomRaider` のアクセス許可を得て `settings.xml`、`profile_backup.xml`、`rr_system.log` を確認。
  - `profile_backup.xml` は245パラメーター・173スイッチ・外部5項目を列挙しているが、`selected` は付いていなかった（何も選択されていない状態で保存されたもの）。
  - `rr_system.log` 末尾: OpenPort未接続（`ERR_DEVICE_NOT_CONNECTED`）を1秒周期で再試行中。
- `Documents\OpenPortWork` のアクセス許可 → `Logs` に2026-09-21のCSV 11本を発見。周期と項目数を集計（`05_environment.md` §5）。**「実車疎通は未確認」とされていた引継ぎ資料の記述を「9/21に成功済み」に更新**。
- `rr_system.log` から ECU ID `2F04785006`、FW 1.17.4877、DLL `op20pt32.dll`、13:51の「51バイト待ちタイムアウト」繰り返しを確認。
- 画面操作でRomRaiderを前面に出そうとしたが、タスクバーのクリックにはエクスプローラーの許可が必要で、この時点では見送った。

## フェーズ2: 外部制御の窓口を探す（11:52〜11:56）

- `C:\Program Files (x86)\RomRaider` の読み取り許可。`src/`（ソース同梱）、`runtime/`（Zulu 8 32bit JRE）、`plugins/`、`run-logger.bat` を確認。
- 最初に**プラグイン機構**を検討: `ExternalDataSource.getMenuAction(EcuLogger)` でインスタンスが手に入る。しかし `ExternalDataSourceLoaderImpl` はアプリのクラスローダーで読むため、自作jarをクラスパスに入れる必要がある。`plugins/` への書き込みは `Permission denied`。
- 次に「作業ディレクトリを `RRBridge` に変えて、そこに `plugins/` を置く」案を検討 → `customize/j2534Libraries.properties`、`lib/log4j.properties`、`i18n` など相対パス依存が多く、J2534 DLL探索が壊れるため却下（`04_romraider_internals.md` §6）。
- **`EcuLogger.getEcuLoggerWithoutCreation()`（public static）を発見** → `-javaagent` なら作業ディレクトリもクラスパスも変えずに入れると判断。`runtime/bin/instrument.dll` があることも確認。
- 公開メソッド `startLogging`／`stopLogging`／`isLogging`／`loadUserProfile` と、CSV記録が private の `logToFileButton` 経由であることを確認。

## フェーズ3: RRBridge v0.1.0 の実装と配置（11:56〜12:00）

- クラウド側コンテナにJDK 21があり、`--release 8` でJava 8向けにコンパイル。RomRaider.jarをX270からコピーしてコンパイル時の参照に使用。
- コマンドの受け口は「ファイル（inbox/outbox）」と「HTTP（127.0.0.1:18765）」の2つ。ファイル経由にしたのは、クラウド側からX270のlocalhostに直接届かず、マウントしたフォルダ経由なら試験できるため（後段のSupervisorでも使える）。
- テスト用プロファイルは、Logger定義v370から名前→IDを引いて作成: basic（P8 rpm、P9 km/h、P13 %、P25 kPa、P2 C、P11 C）、fuel（P8、P12 g/s、P18 V、P58 Lambda、P3 %、P4 %、P13 %）。9/21に8項目8Hzで安定していた構成に近いものを選んだ。
- `Documents\OpenPortWork\RRBridge` に jar・bat・profiles・README を配置。
- コンテナでの起動試験: `premain` は動くが、log4jがクラスパスにないため `NoClassDefFoundError: org/apache/log4j/Logger` で止まる（コンテナ固有。実機では問題なし）。

## フェーズ4: 実機での外部制御試験（12:00〜12:06）

- 12:00 ユーザー「RomRaiderを再起動した」→ しかし `rrbridge.log` が出ない。`rr_system.log` の System Properties を見ると `sun.java.command=RomRaider.jar -logger`、`rrbridge` 関連のプロパティなし → **通常のショートカットで起動されていた**（11:59:27起動）。
- エクスプローラーを「クリックのみ」の権限で許可してもらい、Claudeが RomRaider を File > Exit で終了 → `Documents\OpenPortWork\RRBridge\start-romraider-with-bridge.bat` をダブルクリックして起動。
- 12:03 v0.1.0 起動成功。試験結果は `06_verification.md` §1。**CSV記録中のプロファイル切替でヘッダーが多重化**することを発見。
- この時点でOpenPortはUSB接続されたがECU無応答（`timeout expired waiting for 2 more message(s)`）。
- 12:04 `switch_profile` を追加した v0.2.0 をビルド。jarはRomRaider実行中はロックされるため、RomRaider終了 → 上書き → 再起動。
- 12:05 v0.2.0 で1区間1CSVを確認。**同じプロファイルでも列順が変わる**ことを発見。
- 引継ぎ資料に第13節（実機検証結果）・第14節（決定ログ）を追記し、プロジェクトに保存。

## フェーズ5: リアルタイム転送の検証（12:07〜12:22）

- ユーザー要求: 「CSVだけだとリアルタイム分析ができない。RomRaiderから直接SQLサーバー等に転送し、音声モードのスマホからHTTPのMCPで解析を呼び出せる構造にしたい。ログを取りながら転送できるか検証してほしい」。
- ソース調査で、データ配信の主経路が `QueryManagerImpl.updateHandlers` → `AsyncDataUpdateHandler` であることを確認。`DataUpdateHandlerManagerImpl.addHandler` はタブ用の別経路で使えないことも確認。
- 方式決定: 配列をリフレクションで差し替えて自前のハンドラーを追加 → キュー → spool（正本）→ HTTP送信。受信側は `session+seq` で冪等。
- 受信側にSQLが必要 → sqlite-jdbcをMaven Centralから取得しようとして **HTTP 429（レート制限）**。20秒待って `repo.maven.apache.org` から取得（3.46.1.3、14,127,503バイト、class version 52＝Java 8、`org/sqlite/native/Windows/x86/sqlitejdbc.dll` 同梱）。SLF4Jがなくても警告のみで動作。
- コンテナ内で、受信停止→再送、重複排除を試験して合格。送信スレッドの待機を1000ms→500msに短縮。
- 12:14 v0.3.0 起動。`stream installed (handlers=10 …)`。受信サーバー未起動のまま80サンプル → spoolに保持を確認。
- 12:16 `start-receiver.bat` 起動 → **失敗**。DBファイル（テーブル）は作られたが接続拒否。コマンドプロンプトの表示権限（クリックのみ）をもらって画面を確認 → `ClassNotFoundException: com.romraider.logger.ecu.ui.handler.DataUpdateHandler`（`Receiver` が `Stream.read()` を呼び、`Stream` が `DataUpdateHandler` を実装しているため、RomRaider.jarなしでは読めない）。最初のバッチは `pause` で止まっていたので出力が画面にしか残らなかった → バッチを `data\receiver.log` へ出力するよう変更。
- 対処: 共通処理を `Util` に切り出し、受信サーバーを `rrreceiver.jar`（`Receiver*.class`＋`Util.class`）として別jarに。RomRaider側のjarを差し替えずに済むので、RomRaiderは再起動しなかった。
- 12:18 受信サーバー起動成功 → 停止中の80サンプルが自動で全件送られた。続けて240サンプルで遅延を測定（平均273ms、最大533ms）。
- X270のLinux VM側から `telemetry.db` を直接sqlite3で開くと `disk I/O error`（WALファイルとマウントの相性）→ ファイルをクラウド側にコピーして集計。
- 引継ぎ資料に 13.4〜13.5 と決定ログを追記。

## フェーズ6: サーバー構成の提案（12:25ごろ）

- ユーザー発言: 「VPCというかVPS（レンタルサーバー）。OSもApacheもNginxも決めていないので構成を提案してほしい。自宅PCにVPNを張ってSQLサーバーを立てることもできる」。
- 調査（2026-10-12時点の公式ヘルプ等）: MCPは各社クラウドから接続するため公開が必要。ChatGPTの自作MCPはWeb専用・Business以上（Proは読み取りのみ）、音声モードでは動かない報告あり。Claudeのカスタムコネクタは個人プランでも追加でき、Bearerトークン認証可、音声モードは接続済みツールに対応（カスタムコネクタは未明記）。
- 提案: VPS 1台（Ubuntu 24.04、Caddy、PostgreSQL、Python受信API＋MCP、Docker Compose）。最初に「Claudeモバイル音声から自作MCPを呼べるか」をダミーMCPで検証することを推奨。詳細は `02_architecture.md` §2。ユーザーの決定はまだ。

## フェーズ7: GitHub化（12:34〜）

- ユーザーが空のprivateリポジトリ `zawa356/RomRaider_agent` を作成し、ここに書き込むよう依頼。
- 初回コミット `1486092`「Initial import: RRBridge v0.3.0」を `main` に直接push（空リポジトリのため）。コミット作成者は `zawa356 <zawa356@users.noreply.github.com>`（メールアドレス非公開設定でpushが拒否されるのを避けるため）。
- jar（RomRaider.jar、sqlite-jdbc.jar）はコミットせず `lib/` に置く方式。`build.sh` で `dist/` に配置一式を生成し、X270で動いているものと同じクラス構成になることを確認。
- ユーザー要求「README、設計方針、履歴を詳しく。主に読むのはAIなので要約より情報量重視」→ `AGENTS.md`、`CLAUDE.md`、`docs/00〜09`、`docs/handoff/` を作成（このファイルを含む）。

---

## フェーズ8: v0.4.0 改善（12:45〜13:05）

- ユーザー発言: 「改善する箇所があればどんどんこの環境とGitを触って改善してもらって大丈夫です。すすめてください」。
- `09_open_issues.md` の技術的負債を中心に改善（一覧は `03_rrbridge_design.md` §9）。主なもの: 読み取り系をロックから外しHTTPを複数スレッド化、GET対応、任意のHTTP認証、`list_profiles`、`wait_ms`、`logging_stop` でCSVも停止、設定ファイル、ログのローテーション、送信済みspoolの自動削除、キュー溢れの計数、`mainLoop` の例外耐性、原子的なファイル置換、E行の文字列を保持、受信側の件数修正と `/health`。
- 自己試験 `SelfTest.java`／`test.sh` を追加（30項目）。初回から全件PASS。
- X270の画面操作の許可が30分の無操作で失効していたため再承認を依頼（RomRaider Logger／エクスプローラー／コマンドプロンプト）。
- 配置: RomRaider終了、受信サーバーのコンソールを閉じ、jar等を上書き、受信サーバー→RomRaiderの順に起動。実機での回帰試験は `06_verification.md` §4。全項目期待どおり。

## フェーズ9: 受信API＋Remote MCPサーバーの試作（13:05〜13:35）

- 「どんどん改善して進めて」の指示を受け、`02_architecture.md` §2 の推奨構成の中身を `server/` に試作。VPS・ドメインはユーザー未決定のため、配置はしていない。
- 作業環境の `pip` で `mcp` を入れたところ **2.3.0（v2系）** で、`mcp.server.fastmcp` が存在しない（`MCPServer` に改名）。v2のAPI（`MCPServer`、`custom_route`、`streamable_http_app(stateless_http, json_response, transport_security)`、`ToolAnnotations`）で実装。
- DB層は SQLite／PostgreSQL 両対応（`DATABASE_URL`）。スキーマはJava版受信サーバーと同一（`events.source` 列だけ追加。既存SQLiteには `ALTER TABLE` で追加）。
- 試験: pytest。コンテナに PostgreSQL 16 のバイナリがあったので、`postgres` ユーザーで `/var/tmp/pgrr` に一時クラスタを作って試験（最初 `/tmp/claude-0` 配下に作ろうとして権限エラー、`rm -rf` を含むコマンドは安全確認で拒否されたため別ディレクトリにした）。SQLite 18件、PostgreSQL込みで32件PASS。
- 初回の失敗: 試験データの生成時刻が呼び出しごとに変わり、イベントの重複排除の試験が誤って失敗（試験側の問題）→ 時刻を固定。
- X270 の実際の spool（`rr_20261012_121452.tsv` 330行、`rr_20261012_125843.tsv` 172行）をそのまま PostgreSQL 版の `/ingest` に送り、全件取り込み（320＋160サンプル、イベント4＋9）→ MCP の `list_segments`、`list_events`、`add_event_marker` で照会・記録できることを確認。
- `list_*` ツールが配列を返すとMCPの応答が要素ごとの複数contentに分かれたため、`{"sessions":[…]}`／`{"events":[…]}` の形に変更。
- Docker デーモンがないため、イメージのビルドと起動は未確認（`docker compose config -q` で構文のみ確認）。

## フェーズ10: 別経路でのMCP呼び出し成功、ローカルデータの回収（13:40ごろ）

- ユーザー発言 [ユーザー発言]: 「別経路で、MCPをChatGPTのプラグイン等から呼び出すことは成功しました」。どのMCPサーバー（このリポジトリの `server/` か、別に作ったものか）、どのクライアント・プラン・接続方法（公開URL、認証）、音声モードかどうかは未確認。
- ユーザー依頼「エージェントの方で作ったやつが多分まだローカルにあるデータがあると思うので全部GitHubに上げてください」。
  - リポジトリ側（コード・ドキュメント）は全コミットpush済み（`f66b3b0`）で、未pushの変更はなかった。
  - X270上にしか無かったものを `archive/` に回収: 実車CSV（2026-09-21、11本）、試験で作られたCSV、`outbox` の応答JSON 32件、spool（TSV）、`rrbridge.log`、`status.json`、Java版受信サーバーのログとSQLite（WALをチェックポイントして1ファイル化）、`.RomRaider` の `settings.xml`・`profile_backup.xml`・`rr_system.log`。一覧は `archive/README.md`。
  - 2026-10-10 の ChatGPT 版引継ぎ資料（原本）も `docs/handoff/` に追加。
  - ルートの `.gitignore`（`status.json`、`rrbridge.log` 等）が `archive/` 内まで除外してしまうため、`!archive/**` を追加。ディレクトリ名は既存の除外（`data/`、`outbox/`、`spool/`）と重ならない名前にした。
  - `Downloads` の `OpenPort_X270_*.md` と `Documents\Codex` はフォルダのアクセス許可の確認がタイムアウトし、未回収。

## フェーズ11: 取得速度の可視化とガード（13:45〜14:00、v0.5.0）

- ユーザー質問 [ユーザー発言]: 「このエージェントツールはどれぐらいのスピードが出ているかも送信するようになっていますか。パラメータを選びすぎるとK-Lineのスローに追いつけなくなってデータがうまく取得できない問題が過去にあった。MCP経由で設定がめちゃくちゃにされると全データが取れない事故が起きかねないが、対策はされていますか」。
- 回答時点（v0.4.0）の状態: 各サンプルに時刻は付いており受信側で周波数を計算できたが、RRBridge自身は速度も通信エラーも送っていなかった。項目数の上限も、速度低下時の復帰もなかった。MCPに設定変更の道具はなく、切替は `profiles/` のファイルに限られていた。
- 対応（v0.5.0）: 取得速度の計測と `health` イベント、log4j経由の通信状態の計数（`LinkMonitor`）、項目数の上限（既定20）、切替後の速度低下時の自動復帰。server側に `get_acquisition_health` ツールと、`get_vehicle_status` の `acquisition` 欄を追加し、MCPの `instructions` に「2Hzを下回る構成は提案しない」を追記。
- server の PostgreSQL 試験で `LIKE 'health %'` のリテラル `%` を psycopg が書式と解釈してエラー → `db._sql()` で `%` を `%%` にしてから `?` を `%s` に変換するよう修正。
- 実機: 21項目プロファイルの拒否、log4jアペンダーの取り付けと通信エラーの計数、health／link_error イベントの送信を確認。自動復帰はECUデータが無いため未確認。

## 2026-10-12 時点のX270の状態

- RomRaider: RRBridge v0.5.0 付きで起動中（13:58時点）、ロギング停止、プロファイル basic.xml、session `20261012_135639`。`rrbridge.properties` 配置済み、`profiles/test_21params.xml`（試験用、読込不可）あり。
- 受信サーバー: v0.4.0 で起動中（127.0.0.1:18766、`data\telemetry.db` に selftest 320＋160サンプル）。
- OpenPort: USB接続、ECU無応答。

## 2026-10-14 — 4b-2d-2b-1 初回ロック分離試験

- 別JVMの旧/新writer競合matrixと純粋別lockの反例を追加。初回Linux試験で新writerの診断handle closeがguardを消すためsplit→oldがFAIL。所有handle内検証へ修正後39項目PASS、既存99項目PASS。Windows CIとVPSの結果は後続追記。
- WSL Java未導入はUbuntu公式パッケージのユーザー領域展開で対応。絶対java.security symlinkの初回エラーを修正。VPS1に専用codex clone、baseline99項目PASS。Git資格情報はVPSに移さずlocal ghでpush。

### 2026-10-13 22:47 JST — 4b-2d-2b-1 実検証結果 / PASS (PoCのみ)

- PR https://github.com/zawa356/RomRaider_agent/pull/27; code 36bd679 / docs a1a6fa9。
- WSL/VPS1 codex Linux OpenJDK17.0.20.1 --release8: journal138 + SQLite/receipt344 = 482チェックPASS。VPSにrgなし→grepへ切替、journal試験自体は最初から成功。
- GitHub PR最新a1a6fa9: journal run38407692420のWindows/Linux compile/crash/SQLite実ステップsuccess、spool run38407690527の両OS実ステップsuccess。旧writerライブ読取BLOCKEDは継続、新PoCの別JVMライブREAD成功。実Server E2Eは今回NOT RUN。
- 日時訂正: 前節の2026-10-14表記は記入誤り。実作業は2026-10-13 22:34〜22:49 JST (13:34〜13:49 UTC)。失敗内容・試験実績に変更なし。
- Next: 最新PR head再CI確認→main mergeとmain CI確認→4b-2d-2b-2 watermark独立PoC。製品導入承認待ち。

## 2026-10-13 夜 — 4b-2d-2b-2 watermark実装と故障試験

- 所有handle fsync後に公開するRLC1独立marker、read-only prefix reader、明示SplitLock checkpointを追加。元writer/製品IF/Worker非変更。
- WSLの初回47、live別JVM4追加後51、frameCRC/sequence/UTF8/identity故障5追加後56チェックPASS、旧138と合計194。JVM haltをjournal sync直後/tmp force直後/atomic rename直後に注入し、元原本保全と未公開tailの除外を確認。
- Windows/VPS CIの最新結果は後続追記。Server PR39統合後main CI38409078002成功。

### 2026-10-13 夜 — watermark Windows初回FAILとゲート保持

- CI38409471808/38409589169でWindows fileKey常時nullによるFAIL。Linux/VPSは194+344=538 PASS。既存lock-only PoCの任意key互換へ戻し、watermarkのfileKey必須は緩めずdefault Windowsで3件の安全停止を確認する試験へ変更。Windows watermark56ケースは未実行として明記。
- メタデータ内部設定で解決できる推測は公式ソースのfileKey()常時nullにより撤回。製品起動設定非変更。2b-3結合はBLOCKEDとして安全なOS primitive試験/rotation設計へ進む。

### 2026-10-14 09:46 JST — 中断復帰・最終区切り

- PR28最新CI38410669443/38410669276両OSsuccess。Linux journal197/SQLite344、Windows journal143/SQLite344。ただしWindows watermark56シナリオはBLOCKED/NOT RUN、storage primitive3+拒否/保全3のみ。directory force Windows UNCONFIRMED、Linux SYNCED観測 (物理電源断保証なし)。
- WSL legacy test.shは公式1.1.0-NOV26-2025 compile-only jarをignored lib/へ置いて44 PASS/0 FAIL。最初のjar欠落compile失敗も保存。実車/ECU/GUI/本番は未試験。
- 利用制限中断後、両repo cleanとPR28/40を確認して統合・VPS更新・報告書整備まで完了させる。新設計/2b-3結合へは進めない。

### 2026-10-14 09:51 JST — PoC PR28統合と終了検証

- main e3d76c2、main journal38492256469/spool38492256464両OS試験とjobs success。VPS final f90f103は197+344=541 PASS、mainへ同期。Caddy/SSH/MCPサービスrunning、codex試験Java残存なし。既存サービス変更は実行せず、API機能healthはNOT RUN。
- ドキュメント入口に最終報告・再開点とWindows blockerを追加。2b-3へは進まない。

## 2026-10-14 日中 — 4b-2d-2b-3a原本識別の比較開始

- checkpoint4fa9d43を先にpushし、test-only A/C比較とWindows native B fixtureを追加。Linux WSL/VPS journal222（旧197+比較25）PASS。whole-set/UUID copyの反例と同JVManchor handle closeによるguard喪失を再現。
- Windows native test、CIの最終結果は後続worklogへ追記。CloudPC MCP接続とjr2twt既存gh利用成功。既存認証/サービス/製品形式変更なし。

### 2026-10-14 10:31 JST — 3a比較結果

- PR31 f5d87af CI38495966977両OS実ステップsuccess。Windows native18、A/C25 PASS。VPS222+344=566 unique checks PASS、追加spool322は重複回帰。Windows168+344+18=530。全56 watermarkは依然BLOCKED/NOT RUN、dir UNCONFIRMED。gh run view --logが空だったためGitHub jobs/logs APIで実ログを取得して件数確認。

## 2026-10-14 — 3a-compat独立診断・32bit試験準備

- 3a PR31/main c58a4ba、Server PR42/main31ac365のmain CI38496452266/38496457020適用steps成功を確認。
- 同一native READ handleのidentity/bytes、copy/tamper/quota/legacy-lock負試験、実Zulu8/x86 ActionsをPR32へ保存。新Windows実行結果は確認中。製品配線・watermarkversion変更なし。

### 2026-10-14 10:39 JST — actual Zulu8 x86 successful

- PR32 code032f294 CI38496691143：Zulu8 1.8.0_504/32bit actual data-model assertion成功。native18+READ21+anchor25+split39+watermark safety6=109 PASS。Windows17 x64550、Linux566 unique checks。原本変更/旧mandatory lock拒否/別handle identity bindingを実際のWindows APIで検証。

## 2026-10-14 — 3a-writer-binding native flush基盤

- Agent32/main535929d、Server43/maina9bf1a0のmainCI38497117325/38497121453適用steps successを確認後、独立writer fixtureをPR33へ保存。
- 同一native handle identity/owned prefix/WriteFile/FlushFileBuffers、nativeguard、新旧別JVM競合、quota/部分原本/改変/UTF16/実flush拒否/別JVM haltを追加。Windows runtime確認中。製品writer/marker/Worker/DB非変更。

### 2026-10-14 10:49 JST — native writer primitive合格

- CI38497582903実ログ：x64 writer44/x86 writer45。old↔native/split↔native/native↔native別JVM排他、read共有、flush前後halt、real native read-only flush拒否、partial/tamper保全、quota latchを確認。Windows594 unique checks、x86subset154、VPS566。
- 大きな安全ゲートはWindows directory syncUNCONFIRMED、新marker version/永続expected ledger/highwater/rotationのまま。RLC1再解釈・製品Writer/Workerへの配線はしない。

## 2026-10-14 日中最終verificationと取得障害復旧

- Agent33/Server44通常merge後main Agentbd8e70b/Server5a9cdb3。Agent mainCI38498047914 attempt1はWindows SQLite依存JAR404でFAIL、compile/test前の取得障害。Failed-job rerunを要求しattempt2は全実steps/jobs success。同一version/試験条件を維持しskipで隠していない。
- VPS merged mainjournal222+SQLite344=566 PASS。実Windows17/x64594、Zulu8 1.8.0_504/x86subset154、WSLlegacy44。Server mainCI38498052348success。詳細は日中report/worklog、最終docs-only PRへ保存。

## 2026-10-14 11:10 JST — 3a-writer-integrityのレビュー再現と修正

- 最終レビューでTEST writerにpost-flush payload+CRC rewriteの不足を発見し、新Phase/worktree/checkpoint19f7081からRED213fd22を保存。実Windows x64 CI38499434376/rawjob115642618293でexpected AssertionErrorを再現。x86 runtimeはbaseline失敗でSKIPPED/NOT RUN、Linux journal/SQLite成功。
- c72ad0dでnew frameをWriteFileのexact bytesと照合し、Proof拒否/latch/CRC-valid evidence保全へ修正。GREENは確認中。製品writer/DB/ACKは本PoCと接続しておらず影響なし。

### 2026-10-14 11:13 JST — exact-byte integrity GREEN

- c72ad0d pushCI38499593483実x64/x86成功。rawjobs115643128338/115643128598でafter-flush改変拒否・原本保全・latchを照合。writer46/47、combined596/156。REDを削除せず別commitからfixまで追跡可能。

## 日中追加integrity修正の最終統合

- PR36/Server46 MERGED、Agent main126c174/Server8804caa。mainCI38500236200/38500240744の全適用steps成功、raw Windows main logsでwriter46/47とactual x86を照合。RED→exact-byte fix→GREEN→mainまで追跡可能。4小Phaseのreportを最新化し、次Phase3b設計の再開コマンドを保存。

## 2026-10-18 — Codex acceleration Phase A/B

- Targeted review of PR39–41 found no new critical core defect; existing limitations retained. Read-only Supervisor API/JSON/human CLI added over RLC2, RLM1 and real SQLite, with stable failure codes and no ACK authority.
- RED caught mode=ro WAL/SHM creation; fixed using immutable closed snapshots and explicit active-DB refusal. Native Windows x64 diagnostic scenarios 34 PASS; x86/Linux verification in progress. See handoff/codex_acceleration_worklog.md for current facts.


## 2026-10-18 11:54:12 +09:00 — acceleration Phase C executable projection

Shared v1 conversion sink and opt-in RLC2 adapter implemented. Windows x64 20 checks PASS, including exact legacy JSON/ID/profile comparison, two-source metadata continuity, uncommitted tail exclusion, highwater lag/session/sequence/lane refusal. Linux/x86 and full product regressions running. Source claims remain a documented product-integration gate, not a silently changed v1 contract.


## 2026-10-18 12:10:37 +09:00 — acceleration Phase D isolated SQLite/PostgreSQL E2E

Dedicated preview persistence and explicit CLI implemented. Windows SQLite31/x8632 initially PASS; Linux launcher compile omission reproduced then fixed and Linux31 PASS. Additional deleted-record and foreign-table schema guards added (verification running). Local PostgreSQL two-connection replay and actual Server model validation PASS; no HTTP/ACK. PostgreSQL safety guard3 tests PASS. Python bytecode briefly entered WIP history and was removed in a normal follow-up commit with ignore rules; no secrets were in that artifact. CI pending.


## 2026-10-18 12:22:40 +09:00 — acceleration Phase E output rollback-journal RED/GREEN

Separate-JVM halt reproduced inability to reopen own preview rollback journal. Fixed only positively identified output recovery, preserving strict immutable input ledgers. Windows17 x64 preview34+fault36 PASS; actual x86 and VPS running. Added four transaction halts, concurrent workers, exclusive-lock review, real DB ABORT rollback, source-byte preservation and foreign product DB+journal refusal. RED and fix remain separate commits.


## 2026-10-18 12:37:03 +09:00 — acceleration Phase F reproducible test automation

SHA256 Java dependency manifest, hashed cp312 Win/Linux PostgreSQL driver lock, observed PG image digest and configurable Windows full batch added. Wrong wheel hash rejected before install; valid wrong JAR cache replaced only by pinned SQLite in scratch. Actual Windows full batch with local test PG/Server models is running. CI wrapper integration and duplicate-run cancellation implemented; final CI pending.


## 2026-10-18 13:18:30 +09:00 — acceleration Phase G manual preflight and workload proof

Read-only manual hints/source-only RLC1/RLC2 inspection implemented. Final local migration18 Windows x64/19 actual x86 PASS; pending state not mislabeled corruption, mixed input blocks projection. Default1k/4-session and large10k/11-session workloads PASS; exact10100 records/10111 receipts/22 cursors, no ACK/original change. Same-format hex allocation optimization measured with full before/after table, and new x64 reader verified10001 old x86 receipts byte-identically. CI running; see ingress_preflight_load.md and worklog.


## 2026-10-18 — Phase H preview checkpoint integrity
- RED b032e04: an event key replacement with unchanged row counts was accepted and duplicated on replay.
- Fix validates saved per-source receipt extent, contiguous old projection prefix and exact prior record IDs before writes; adjusted aggregate counters cannot hide a missing committed row. Evidence remains intact and requires manual review.
- Active-source append and a third rotated source still import only new rows. No product schema/ACK changes.

## Phase I-1 — versioned isolated multi-source schema
- Implemented Rlc2IntegrationSchema and reused existing preview CREATE schema statements without changing preview behavior. Dedicated versioned migration, rerun/read-only verification, rollback, legacy lane inventory and preservation are real code.
- Windows17 x64 schema13 PASS. Full preview/fault/load regression and x86/CI pending; no production migration.

## 2026-10-18 Phase I final implementation record
- PR52–58 integrate isolated multi-source storage contract/schema and shared atomic backend, snapshot-to-commit change detection, full output schema validation, independent Supervisor axes, actual loopback Server HTTP/private PG and owned process-stop faults, CLI and automated platform/load verification. D-057–D-061 and C20–C24 capture decisions/contracts.
- RED d08860d/0a27d0d/15f04f3 were fixed and verified in the final stack. Actual Windows64/32/Linux and SQLite/PG/HTTP results are in handoff/codex_product_integration_report.md, with NOT RUN/blocked product adoption and Actions quota constraints explicitly retained. No production runtime migration, ECU operation or persistent new-path ACK enabled.

## 2026-10-19 — Phase II cooperative ownership candidate
PR60–68: stable bootstrap, RLLO1 retained ownership/legacy gate, opt-in product scopes, synthetic publication/snapshot boundary, copied-v1 inventory migration, real JVM failures, cooperative10k load, read-only status/manual recovery and actual Worker/Engine competition. See [final report](handoff/codex_phase2_report.md) for exact local/CI/merge evidence. Production migration/ACK and Windows directory durability remain independent gates.

## Phase III deployment candidate
Reproduced UNBOUND_ROOT: existing RLLO1 can acquire the same session under two roots. Added paired deployment binding and bound RLI2 entry with rollback on precommit binding change. Actual Windows junction/ACL negative tests; platform evidence is recorded in Phase III handoff.

Phase III adds RMI1 reference cleanup (RED10 leaked references, GREEN0 newly retained), strict read-only copy verification, bounded RLBA1 role/hash acceptance and isolated rehearsal. Partial/tampered copied evidence refuses; original v1 and ACK stay unchanged. Full new-harness copy/crash matrix remains an explicit next gate.

## 2026-10-19 Phase III final publication

PR70–73: RLDB1固定配置、read-only readiness、RLBA1 backup/RMI1 rehearsal、copy-state CLIと6子JVM fault boundaries。上記時点で未成立だった新harnessのcopy/crash matrixを今回追加した。hardlink target/source aliasとrecovery sidecar aliasの実RED→GREEN、schema reference leak cleanup。検証head ed8efd6、Windows64/actual32/Linux/HTTP35/Server57受入。詳細と未成立条件は [報告](handoff/codex_phase3_report.md)、[証跡](handoff/phase3_validation_evidence.md)、[追記log](handoff/codex_phase3_worklog.md)。CI NOT RUN。本番/正式ACK/Session rebindは未解禁。


## 2026-10-19 — Phase V initial hardening

Reproduced 32 accepted cursor/output mutations against Phase IV main (9 controls/checks passed). Added whole-cursor RLC1 payload evidence, symmetric cross-run UUID collision rejection, frozen original projections, exact typed Vault/all-eight-table RLI2 verification and private no-overwrite staging publication. Initial expanded Windows x64 acceptance: 56/0 including four child-JVM halt boundaries. Final exact-head matrix and limitations are recorded in Phase V worklog/evidence. Historical Phase IV #79/Server #61 were already merged before this session. Production migration/ACK/real-car access remain disabled.

## 2026-10-19 — Phase V additional RED/GREEN and final validation baseline

Windows accepted a byte-identical physical source replacement between classification and staging; native RLC2 reader/marker revalidation now refuses it. Four stored-v1 mutations retaining the old hash were also accepted: body replacement, missing unACKed body, changed ACKed timestamp and changed sequence. Compare actual retained JSON/canonical fields; keep ACKed NULL bodies legitimate, missing unACKed bodies UNKNOWN. Final implementation b4b909c,61 focused cases pass on JDK17x64/actual Zulu8x86/Linux17; Linux Phase III/IV/large multi-session and actual owned HTTP35/Server57 verification are in the Phase V evidence. Windows full batch is recorded separately at its exact frozen head. Phase V PRs stay unmerged with CI NOT RUN.
## 2026-10-20 — Phase VI writer concurrency RED and first correction

Separate JVM reproduced reserved lock without sidecars and vault-only staging completion despite a late rollback journal. Added independent legacy snapshot and explicit unproven-writer stop gate. Tests use only new synthetic fixtures; final heads/platform results are maintained in [Phase VI evidence](handoff/phase6_overnight_evidence.md). No production/ACK/Worker/service action or merge.

## 2026-10-20 — Phase VI mapped-drive gate

Remote+NTFS simulation passed the old path-only gate (RED). Added read-only Win32 fixed-drive and stable device-map checks before RLDB1/RLDB2 layout traversal, with injected refusal and bounded subprocess tests. Existing local NTFS passes actual Win32 queries. Actual SMB/subst/volume-mount changes NOT RUN; no network share access. Fixed-head platform/transition regression follows in Phase VI evidence.

## 2026-10-20 — Phase VI late parent-replacement RED/GREEN

Actual child parent replacement caused the prior stager to write a competing empty internal RLI2 before later refusal. Native parent/work identity revalidation now refuses before that write; development10 checks PASS for directory replacement and actual Windows junction insertion, preserving competitor bytes, moved own evidence and original/ACK bytes. Exact tested source heads and final matrix follow in Phase VI evidence; no global race or power-loss claim.


## 2026-12-22 Windows 製品化 Sprint W1

- 既存の旧TSV経路と旧 production レーンを調べ、どちらも使わず、RomRaider 内は追記専用の原本、外は別プロセスのアプリという新しい経路を作った（D-084）。
- 本物の RomRaider 1.1.0 に合成ECUをつないだ試験で分かったこと（コードと合成試験で確認。実車では未確認）:
  - 高速ポーリング中に項目を変えると、直後の周期に前の項目の応答が新しい項目へ割り当てられる。要求を出し直させ、さらに2件捨てる必要があった。
  - 外した項目をすぐ選び直すと、RomRaider は「追加→削除」の順で処理するため、選択済みなのに要求されなくなる。
  - 変換結果が NaN/Inf のとき、RomRaider は 0.0 を返す。
- 独立レビューで分かったこと: チェックサムの合わない応答は、ログに `Bad Data response` を残すだけで直前の値として再配信される。最初の実装はこれを新しい測定として記録していた。合成ECUに壊れた応答を追加して再現し、記録しないようにした。
- Windows CI の最初の失敗は、試験の手順が Git Bash に無い `unzip` を使っていたため。32bit Java 8 での記録・アプリ・遠隔計画・RomRaider結合の試験は、この時点で成功していた。
- PR #109 は差分を読み、製品の経路に関係しないため取り込まなかった。

### 2026-12-22 X270での受入（段階1〜3の途中まで）

- 導入と起動は期待どおり。登録は、アプリの通信が Java 標準の User-Agent だったため、本番 Server の手前の Cloudflare に 403（error code 1010）で拒否された。X270 の実機で確認。
- 合成環境には Cloudflare が無く、W1 の試験では見つからなかった。アプリに固有の User-Agent を付け、試験用の偽Serverも、それ以外の名乗りを 403 にした。
- Server側の以前の記録には「`Java` は通る」とあるが、現在は Java 8 の標準の名乗りが拒否される。
- 修正版 `d349303` で登録に成功し、合成データ102件（観測100、イベント2）が欠落・重複なく `synthetic` として本番Serverに入ったことを、Server側でも照合した。

## 2026-12-23 計測データの gzip 圧縮（Issue #122、Server #148）

- 手元で確認: 対応前の Server（`37c44d1`）は gzip の本文に `400 {"detail":"There was an error parsing the body"}`（`error.code` なし）を返す。
- 試算: 2026-09-21 の実車CSV 8本（8〜19項目、2.6〜8.0Hz）を送信形式に組み直し、gzip level 6 で圧縮した。本文の大きさは1秒ごとの送信で17〜23%、2秒ごとで13〜16%、128件ずつで7〜9%。HTTPヘッダーとTLSは含まない。実際の送信を測った値ではない。
- 手元の結合（loopback、PostgreSQL 16、合成2048件、Server `936a1dc` = 未マージの PR #170）: 対応前 → 対応 → 対応前へ戻す → 対応 → 本文の破損1回、の順に同じアプリで送り、欠落・重複・隔離なし。保存された内容は原本と一致。128件の要求は約40.9KBから約4.7KB（1項目の合成データなので、実データより縮みやすい）。
- 未確認: Cloudflare 経由、X270 の Java 8 での負荷、実際の通信量。
- 追加（同日、Server側からの依頼）: 応答に印が無くなったら 200 でも非圧縮へ戻すようにした。Server の PR #170 が `main` へ統合されたので（`0b11551`）、CI の通し試験の Server をこの版へ上げ、圧縮した送信が実際に使われたことも確かめるようにした。
- 取り決めの改訂（wire v1.4.1、Server PR #172、`cfca42d`、未マージ）と照合し、実装の変更は不要だった。手元の結合に通知停止（`ROMLOGGER_ANNOUNCE_GZIP=false`）と再開を加え、合成2816件で欠落・重複・隔離なし。停止後は1回だけ圧縮で届き、次から非圧縮になった。
- Server の gzip 対応（wire v1.4.1）が 2026-12-23 15:23 JST に本番へ反映された（`38b9dcc`、Server側の報告）。CI の通し試験をこの版へ上げた。Cloudflare 経由では、圧縮した要求に 401 と `accept-encoding: gzip` が返ることを Server側が確認。登録済みの端末からの圧縮送信と実際の通信量は未確認。
