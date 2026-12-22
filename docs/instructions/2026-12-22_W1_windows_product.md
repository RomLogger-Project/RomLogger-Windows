# Windows Sprint W1 — RRBridge 製品化再開・現行Server統合

- 日付: 2026-12-22 JST
- 親Issue: [#110](https://github.com/zawa356/RomRaider_agent/issues/110)
- 対象: `zawa356/RomRaider_agent`（既存のWindows版RomRaider拡張。新リポジトリ・新ロガーの作成は不要）
- 関連: [RomRaiderServer](https://github.com/zawa356/RomRaiderServer)、[RomLogger_AndroidApp](https://github.com/zawa356/RomLogger_AndroidApp)
- 指示書ブランチ: `instructions/w1-windows-product`／統合実装ブランチ: `sprint/w1-windows-product`
- 観測時点のAgent main: `cfa7543fbf7de9d2aad1a38f064337b26a6784aa` (#108統合後)。#109は未マージのWindows CI診断Draft。旧stackを起点にしない。

## 1. オーナーの方針と今回のゴール

PoCや研究用のゲートを延々と積み重ねる段階から、実際に使える製品を短いスプリントで完成させる段階へ移行する。必要十分な品質で使える一本の経路を作り、後で実地結果に応じて改修する。既存Javaエージェント・RomRaider Logger・OpenPortの既存Windowsドライバを活用する。新しいGUI、ECUプロトコルやJ2534ドライバの自作は不要。X270は本日スリープ中なので、クラウド環境中心に実装し、X270なしで可能な範囲は最後まで完了させる。

最初の製品候補のユーザー導線:

1. Windows配布ZIPを展開。既存RomRaiderのインストール先を選択し、ServerのHTTPS URLとWeb Consoleで発行したペアリングコードを入力する。UUIDやトークンを手入力させない。
2. 既存RomRaiderの画面で計測・記録。RRBridgeが観測を永続化し、現行Serverへ送る。回線が切れても記録は継続し、復旧後に再送する。
3. ChatGPT/Claude → MCP → Serverで承認された計測計画を取得し、安全にRomRaiderの計測項目を切り替え、記録を継続する。Serverが示す状態と実際の適用結果が整合する。
4. 現行Server/Web Consoleから観測・記録・同期の状況が確認できる。Windows側は簡潔な起動・設定・接続状態表示があれば十分。

当面はSubaru SSM/K-Lineの既存RomRaider対応範囲。Androidと共通のServer契約を用いるが、AndroidのUSB、GPS/IMU、J2534研究などを移植する必要はない。新しいServer、外部IdP、メッセージブローカー等を追加しない。ロガーのMCP実装も不要。

## 2. 開始時の確認と優先順位

- 最新mainをfetchし、`AGENTS.md`、`CLAUDE.md`、`docs/00_index.md`、`docs/09_open_issues.md`、`docs/product_v1_implementation_progress.md`、`docs/03_rrbridge_design.md`、`docs/04_romraider_internals.md`、必要な旧Phaseの証跡を確認する。
- 古いAGENTS/ドキュメントのdated entryは歴史。今回の製品候補作成とクラウド隔離試験はオーナーが承認済み。ただし旧実験のlaunch/production/formal ACK等の禁止・未証明状態を事実なしに解除したり、本番を許可したりしてはならない。製品候補の隔離Server ACK試験と旧実験レーンのformal ACK認定は区別する。
- Server最新main、関連PR（#103ペアリング、#147 M3遠隔計画）、OpenAPIおよび最新の製品契約、実装・テストを確認してSHAを固定する。古い `docs/interfaces/server_agent_wire_v1.md` は設計ベースラインも含むため、現行実装と後続契約を照合。Androidでペアリング／再送／プロファイル反映が成立している実装・受入も参考にする。Server/Androidを勝手に変更しない。契約差や必要な追加は適切なリポジトリにIssueとして記録し、他の作業は進める。
- #109はテスト・診断改善。必要なものだけ独立に査読し、根拠を明記して採用する。PRを勝手にmerge/closeしない。以前の合成限定・未証明をPASSに変えること自体は成果ではない。
- 既存の `Stream`、`Agent`、`DurableSpool`、`ProductSender`、`IncrementalTsvBridge`、`ProductBridgeWorker` 等について、存在・接続関係・実態をコードで確認し、最短の実用経路を選択する。旧Receiver／PoC Serverは製品Serverに置き換えるが、既存ユーザーデータや旧実験コードは破壊しない。
- P0/P1（安全、漏洩、データ消失、主要機能不全）は修正する。P2/P3は支障がなければIssue化して先に進む。研究の網羅やテスト件数の多さではなく利用可能な流れを成果とする。重大な判断だけ保留にし、独立作業を継続する。

## 3. 安全境界・環境

**今回はクラウドでの実装・配布候補生成・合成受入のみ。X270に接続・起床させない。**

- Claude Codeクラウド、GitHub Actions（Windows runner含む）、必要ならUbuntu Labの独立Docker Compose＋PGを使う。実車・X10・X270・実OpenPort/ECU、本番VPS/本番DB/MCPへの接続・変更は禁止。公開CIから自宅LANへ接続しない。テストはsyntheticであることを保持し、実測と混ぜない。実ログは公開CIへ持ち込まない。
- ECU書込・ROM読書込・DTC消去・リセット・FW更新・車両制御・任意バイト送信を追加しない。既存のRomRaider読取とロガー記録・項目変更のみ。任意コード実行、任意ファイル操作、外部からの直接リモートシェルも禁止。既存ガード（項目上限、速度低下、対応定義、操作許可等）を弱めない。RomRaider本体やドライバを無断で改変しない。
- 製品ServerのHTTPS/認証・scope・ACK厳密判定を守る。資格情報のログ、平文CLI引数、GitHub、CI artifactへの混入禁止。Windowsユーザー専用の安全な保存を採用（既存手法が不足なら適切なACL/OSストア）。使用端末・車両・Serverのbindingを再登録で混ぜない。TLS検証を無効化しない。合成試験は既存契約で許されるloopback又はテスト専用CA等を使う。
- 独立したspool、設定、ディレクトリ、ポートを利用する。旧TSV/CSV/spoolを無断削除・上書き・再送しない。単一の所有Writer、永続化、異常時の明示エラーを担保する。欠測を捏造しない。クラウドでは製品本番の切替や旧レーンの有効化をしない。
- 公開OSS資産・既存ライブラリを活かし、バージョン、入手元、ライセンスを確認。RomRaiderのGPL等への対応を記録し、許可・条件を確認していない本体JAR、JRE、ドライバ、XML等を再配布しない。必要なものは利用者提供もしくは公式入手を基本とし、CIで取得する場合も版・出所・検証方法を固定する。

## 4. 並列トラックと成果物

Claudeのプロジェクトの複数スレッド／サブエージェント／worktreeを活用する。最初にW1-Aで境界と契約を共有、以降はB/C/D/Eを相互に独立したブランチで並列実行してよい。AはIssue整理を並行継続、Eは早期からCI・結合環境を構築。競合しやすいファイルは担当を決め、共有インターフェースは最小限とする。並列数は最大5〜6を目安にCI・Labの負荷を見て調整する。単一の統合担当が最後に成果を取り込む。重複PRを作らず、必要なら同一PRに修正を集約。

| ID | タスク | 主な責務・完了条件 |
|---|---|---|
| W1-A | 現状・Issue・製品ロードマップ | 最新SHA、既存実装、旧PoCと製品との差、未解決事項を確認。実用経路選択、各トラックの合意、GitHub上の課題・ milestone整備、台帳 |
| W1-B | RRBridge取得・ローカル記録 | 既存RomRaider読取経路から製品観測へ正しくマッピングし、永続化・run/segment・定義revision/sequenceを管理。合成fixtureから記録でき、再起動時にも未送信保持 |
| W1-C | ペアリング・Server配送 | Server契約に沿った初回登録、接続設定、認証、バッチ配送、ACK／再送、状態表示。別車両への混入や保存失敗を防止 |
| W1-D | 遠隔計測変更 | M3契約、承認済み計画取得・照合・結果返送、ロガーの安全な切替、継続記録。模擬承認から反映までの計測 |
| W1-E | Windows配布・CI／統合受入 | Java 8 x86互換、実行可能な配布ZIP、Windows Actions、合成E2E、ユーザー向けセットアップ／受入手順 |

### W1-A: 棚卸しとIssue登録

既存 `docs/09_open_issues.md` と実際の全Issue/PRを照合する（2026-12-22確認時、通常Issueは見つからなかった。#110が今回の親）。既存PRを再起票する必要はない。適用する計画は下記の3段階を基本とし、GitHub Milestonesを作れるなら登録し、各必要なIssueに紐付ける。権限不足なら `docs/progress/W1.md` と通常Issueで管理し、権限不足を明記する。

| Milestone | ゴール |
|---|---|
| Windows W1 — Cloud MVP | 現行Serverに接続する候補、Windows用ZIP、合成E2E、課題整理。未検証ハードウェアの区別 |
| Windows W2 — Field acceptance | X270のWindows/既存RomRaider/実際のJRE・ドライバでの導入、停車中の読取、ネット断再送、遠隔計測変更、本番Server結合。実行時は別途オーナー許可 |
| Windows W3 — v0.1 release | W2のP0/P1修正、配布・初回設定・README・リリース手順を整備。実用開始 |

追加機能や旧研究の残件は現行製品経路に必要かにより分類し、優先度・依存・受入条件・関連旧PR/Issueを記録する。無関係な旧課題を大量起票しない。現在のW1タスクは担当単位のIssueに分け、#110とリンクする。古いIssue/PRの整理は提案にとどめ、勝手に閉じない。

### W1-B: 既存ロガーの製品記録経路

既存のJavaエージェントを基本とし、既存RRBridgeから現行製品契約の観測へつなぐ。RomRaiderのデータ更新ハンドラーで重いI/Oをしない。可能なら従来のイベント取得と永続spoolを直接つなぐ。適切な既存追記TSV importer/workerが使えるなら再利用してよいが、旧ファイルへの依存・Writer/Reader所有権・部分レコード・再起動offset・重複/欠落を検証する。シンプルな新規製品専用レーンが安全かつ小さいなら選んでよい。既存の未証明なproductionレーンを単に解放する方式は禁止。正規化したパラメーター識別、単位、捕捉時刻、実/合成、欠測、不変record ID、run/segment/sequence、profile revisionを契約に合わせる。定義の対応が不明なら欠測／非対応として扱う。ログの不変性・永続性を通常の再起動、通信断、送達ACK消失、旧記録との分離で確認する。監査用の複雑な自作フォーマットや追加層をむやみに増やさない。

### W1-C: 登録・送信

Androidと同じServerの端末ペアリング契約を利用。URL・コードを入力→割当の取得・安全な永続化→登録完了として扱う。GUIの新規大型実装は不要（既存の起動/設定に小さな設定画面又は簡潔な対話スクリプトでよい）。再登録／失効／間違ったURLの扱いは明示。登録途中の保存失敗では成功表示・送信しない。URL・割当と資格情報の整合を保ち、別車両への旧spool流用を禁止。バッチACKは現行契約の全件確定を確認してから処理し、401、5xx、断線、ACK応答消失の再送で欠落しない。永続化前に送信しない。生の秘密は出さず、最終同期時刻、未送信件数、接続/登録状態を確認可能とする。

### W1-D: 承認済み計測計画の配送と適用

Server M3の最新claim/lease/reconcile等の契約を確認し、既存Androidの受入も参考にする。ロガー側からのHTTPS pollingを既定2秒程度とし、承認済み計画から記録反映まで10秒以内を目標（模擬環境で計測条件・最大値・中央値を報告）。並列送信と分離し、切断時の過負荷を避ける。プロファイル切替は既存 `switch_profile` / `loadUserProfile` 等の安全な入口とEDT規則を利用。LLMからの任意XML、任意パス、ID未対応・古い定義、許可外操作は通さない。OEM定義との対応・パラメーター数制限・取得速度の既存ガードを維持する。同一run内で新segment/revision、欠測・失敗を明示し、適用結果を現行契約で返す。適用できなければ旧計画維持又は安全停止、ローカル停止を優先。期限、重複／再配送、通信断、再起動、次の連続計画を検証する。実際に有効なプロファイルと観測が確認される前に「実適用確認済み」としない。模擬での結果と実車での結果は別。製品候補に機能を組み込むが、実機・本番で有効化するのはW2の承認後。

### W1-E: Windows配布・CIと実用品としての受入

- X270の基準環境は既存文書にあるRomRaider同梱Java 8 32bit（Zulu8 x86）。ビルドは既存 `build.sh`／`test.sh`、Java 8 bytecode互換を維持。既存javaagentの依存制限を守り、必要なら既存の別プロセス構成を使用。sqlite-jdbcなどネイティブ依存も32bit実行可否を確認。Windows runnerで実際のx86 Java 8を起動できれば検証（32-bitの証跡を残す）；x64だけの実行やbytecode確認だけをx86 PASSにしない。実機入手が必要なDLLやRomRaider互換性は未実施と明記。テスト用のmock/fixtureを製品に混ぜない。
- Actionsのビルドとartifact（例 `romlogger-windows-w1-<sha>.zip`、SHA256、ビルドSHA、版、依存/ライセンス情報）を作り、ユーザーがダウンロード可能にする。Windowsの一般ユーザー・スペース/日本語を含むパス・既存RomRaiderを破壊しない起動方法を優先する。製品候補は標準起動で実機・本番を自動接続させない。試験専用の動作とW2で実機に持ち込む配布候補を区別し、設定・操作により現実の用途に進める設計とする。実機でしか解除・検証できない条件はW2に明記する。
- 隔離した現行Server/PGを用い、合成のWeb Console相当の登録→送信→参照→通信断／再送→再起動→失効→承認計画→切替→新しいsegmentで記録継続を確認。適切なrole/認証でMCPと同じ計画経路、又は製品Serverの正規の承認APIを使用する。隔離環境のみの動作であり、本番MCP音声実験とは区別。拒否系は安全・認証・データ消失に直結するものを優先する。DB記録を照合する。
- Windows上は可能な限り既存RomRaiderを模擬ECUやfixtureで使用し、ロード・プロファイル変更など実際の連携を検証する。困難でもスタブで先に実装し、足りない実機条件をW2に移す。この理由だけで他の完成成果を止めない。

## 5. 自律作業とツール活用

- GitHubの読み書きは既存GitHub連携/CLI、Issue・PR・進捗管理に使用。Serenaがその環境で使えるならコード索引と安全な変更に利用、使えなければrg/標準ツール。Context7は利用ライブラリの仕様確認（最新docsと採用版の差を確認）、公開OSSや既存RomRaiderの参考実装は根拠付きで活用する。SuperpowersやEngineeringで必要十分な設計・タスク分割・TDD、code-simplifierは変更範囲の簡素化、pr-review-toolkitは独立した安全・認証・永続性レビューに用いる。プラグイン未対応はブロッカーにしない。調査自体を主目的にしない。
- 作業開始時に本指示書をfetchし、最新mainから統合ブランチを切り、本指示書のコミットを取り込む。必要な場合はcherry-pick（指示書ブランチに他の製品改変は含めない）。各トラックは統合ブランチの共通起点から個別worktree/branchを作る。早めに実際の機能を作り、テストと修正を反復する。指示書・台帳・関連契約文書を含めて履歴を残す。必要なら既存PR #109担当結果を調べるがマージは独立レビュー後の判断。
- 報告やIssue登録は公開可能な内容のみ。指示書・実装はPRで管理、mainへの直接push、勝手なPRマージ・リリース、本番配備は禁止。Draft PRでレビュー依頼。
- ユーザーが不在でも、現行契約と本指示書に収まる技術判断は自分たちで行う。実車・実機・本番・秘密・契約変更等の許可待ち部分はBLOCKED/NOT RUNとして切り分ける。時間を使い切ることが目的ではない。完了条件を満たせば終了する。

## 6. 完成条件と引継ぎ

最低限、実際に使う記録・送信経路（B/C）、遠隔変更（D）、配布物と導入経路（E）、W1〜W3のGitHub管理（A）が統合され、最新HEADで関連CIが成功すること。隔離試験でP0/P1がないこと。X270実機が必要で試せない項目は合否を捏造せずNOT RUN/BLOCKEDとしてW2に移す。クラウドCI上の再現可能な試験を保つ。主要機能の未実装はMVP完成と呼ばず、理由と継続Issueを示す。

統合担当は:
1. `docs/progress/W1.md` に各タスク状態、採用経路、基準SHA、契約、変更点、Issue/Milestoneリンク、CI/artifact、試験結果、未確認、残P0/P1/P2をまとめる。AGENTS/README/索引/09_open_issues等を最新化し、旧記事は履歴として残す。接口変更は `docs/10_interfaces.md` を更新。履歴・決定を既存規約のファイルへ追記。
2. 最短のX270実機受入手順（ZIP取得・インストール・合成データ→停車中実ECU読取→送信・再送→計画変更、既存環境の退避/戻し方）を用意。実車・本番は今は実行しない。
3. main向け統合Draft PRを1本作り、各子タスク、Issue、CI、artifact、受入証跡を集約。独立レビュー後重大指摘を直し、最新HEADのCIを確認してChatGPTレビュー依頼を投稿する。
4. 終了報告を「できたこと／使える配布物／未検証／オーナー判断が必要なこと／次のW2の最短手順」に絞る。自動マージ・本番反映は行わない。

**製品候補が動くように作ることと、実車・本番受入をPASSと宣言することは異なる。W1で前者を達成し、W2で後者を確認する。**
