# Windows版 RomLogger の導入と日常操作

対象: 配布ZIP `romlogger-windows-w1-<sha>.zip` を使う人と、そのServerの管理者。
利用者向けの短い説明はZIP内の `README.txt`（元は `packaging/README-user.txt`）です。実機での受入は [w2_x270_acceptance.md](w2_x270_acceptance.md)（一部実施）。

## 1. ZIPの入手と確認

GitHub Actions の `W1 product` を開き、対象コミットの artifact `romlogger-windows-w1` を取得します（保存期間30日、GitHubへのログインが必要）。artifact を展開すると、配布ZIPと `.sha256` が入っています。

```powershell
Get-FileHash .\romlogger-windows-w1-*.zip -Algorithm SHA256
Get-Content .\romlogger-windows-w1-*.zip.sha256
```

値が同じことを確かめてから、配布ZIPを「すべて展開」します。日本語や空白を含む場所でも使えます。管理者権限は要りません。

手元で作る場合は `ROMRAIDER_SRC=<RomRaiderのソース> scripts/product/package.sh`。RomRaider・Java・ドライバー・定義ファイルは入りません。

## 2. 登録

管理者がServerで車両を作り、コードを発行します（Web Console、または次のコマンド）。

```bash
python -m product_v1.admin --vehicle-only --display-name "車両名"
python -m product_v1.enrollment issue --vehicle-id <vehicle_id>
```

利用者は `RomLogger.cmd` を開き、Server URL とコードを入れて「登録」を押します。コードは1回だけ使え、既定で5分で切れます。端末トークンはWindowsの利用者単位の保護（DPAPI）で保存されるので、別のPCや別の利用者へコピーしても使えません。

## 3. 日常の操作

1. `RomLogger.cmd` を開き、「RomRaiderを起動」を押す。
2. RomRaider Logger で項目を選んで接続する。「記録中」と毎秒の回数が出る。
3. 終わったら RomRaider を閉じ、未送信件数が0になったら RomLogger を閉じる。

RomRaider を直接開いた場合は記録されません。項目は最大20個、取得速度は毎秒2回以上が目安です。

コマンドでも確かめられます。展開したフォルダーで実行します。

| コマンド | 内容 |
| --- | --- |
| `RomLogger.cmd status` | 登録、記録、最終同期、未送信件数。動作中でも使えます |
| `RomLogger.cmd selftest` | このPCで資格情報の保護とSQLiteが使えるか。Serverへは送りません |
| `RomLogger.cmd run` | 画面なしで送信だけを続ける。Ctrl+C で終了 |
| `RomLogger.cmd testdata` | 合成の計測を100件作り、今の登録先へ送る。画面からRomRaiderを起動し、計測していない状態で使う。Server上でも `synthetic` と表示される。**試験用の車両に登録したときだけ使う** |
| `RomLogger.cmd requeue` | 隔離した記録を未送信へ戻す。Server側の不具合が直った後に、RomLoggerの画面を閉じてから使う |

## 4. データの場所

`%LOCALAPPDATA%\RomLogger`（通常 `C:\Users\<利用者>\AppData\Local\RomLogger`）。

| 場所 | 内容 |
| --- | --- |
| `config.properties` | RomRaiderの場所、遠隔変更の有効・無効。`gzip.enabled=false` を足して起動し直すと、送信データの圧縮を止める |
| `binding.properties` | 今の登録（Server、車両、端末のID。秘密は入らない） |
| `bindings\<端末ID>\journal` | 計測の原本。自動では消えません |
| `bindings\<端末ID>\outbox.db` | 未送信と送信済みの管理 |
| `bindings\<端末ID>\credential` | 端末トークン（暗号化済み）。**渡さない・公開しない** |
| `logs` | 動作ログ。上限付き |

## 5. 更新と、前の版へ戻すとき

1. RomLogger と RomRaider を両方閉じます。`rrbridge.jar` は RomRaider が開いている間は置き換えられません。
2. `%LOCALAPPDATA%\RomLogger` を別の場所へコピーします。
3. 新しいZIPを**別のフォルダー**へ展開し、そこから開きます。上書きはしません。

問題があれば、新しい方を閉じて前のフォルダーの `RomLogger.cmd` を開きます。前の版がデータを開けないと表示したら、そのまま使わず、今の `%LOCALAPPDATA%\RomLogger` の名前を変えて残し、管理者に相談します。手順2のコピーへ戻すと、送信済みの記録をもう一度送ることがありますが、Serverは同じ記録を重複させません。

## 6. 削除

RomLogger のフォルダーを消します。RomRaider とレジストリは変更していないので、いつものショートカットはそのまま使えます。データも消す場合は未送信が0なのを確かめてから `%LOCALAPPDATA%\RomLogger` を消し、管理者がServerで端末を失効します。

```bash
python -m product_v1.credentials revoke --device-id <device_id>
```

## 7. 表示ごとの対処

| 表示 | 意味と対処 |
| --- | --- |
| E1 | ファイル不足。ZIPをすべて展開し直す。ネットワーク上の場所（`\\server\...`）からは開けない |
| E2 | RomRaiderが見つからない。`RomRaider.jar` のあるフォルダーを選ぶ |
| E3 | Java（`runtime\bin\javaw.exe`）が無い。Java同梱版のRomRaiderを入れる |
| RomRaiderは既に起動しています | RomRaiderを閉じ、RomLoggerのボタンから起動する |
| RomRaiderは起動していません | 記録には「RomRaiderを起動」が必要 |
| 未登録のため記録していません | 登録してから計測する |
| 待機中 | RomRaiderで接続すると記録が始まる |
| RomRaiderの準備中です | 起動直後は正常。続くときは、この版のRomRaiderに対応していない可能性がある。`logs\agent.log` を管理者へ |
| 計測値を待っています | ECUが応答していないか、RomRaiderで項目を選んでいない |
| Serverの手前で接続を拒否されました（403） | Server URL を確認する。正しければ、管理者が Server の手前（Cloudflareなど）の拒否の記録を調べる。アプリの User-Agent は `RomLogger-Windows/<版>` |
| 計測中は登録し直せません | 別の車両のデータが混ざるのを防ぐため。RomRaiderを閉じてから登録する |
| 登録した車両と違うECUの記録なので送っていません | 登録時と別の車両で計測した記録。PCに残る。その車両のコードで登録してから計測する |
| 計測中に別の車両で登録されたため記録していません | RomRaiderの計測を止めて、始め直す |
| 未送信件数「ほかに取り込めない記録があります」 | エラーの欄に理由が出る。待っても消えない。記録はPCに残っているので、そのまま管理者に相談する |
| 未送信件数「ほかに取込待ちの記録があります」 | 記録から送信台帳へ移している途中。0件と表示され、この文が消えてから閉じる |
| 登録時と違うECUのため記録していません | 車両を確かめる。同じ車両でECUを交換・書換したときだけ「このECUを許可…」を押す。別の車両なら、その車両のコードで登録し直す |
| 別のRomRaiderが記録中のため記録していません | 余分なRomRaiderを閉じる |
| 記録を保存できません | 空き容量を確かめる。直ると再開する |
| Server接続「未接続」 | 通信を確かめる。記録は続き、自動で送り直す |
| Server接続「再登録が必要です」 | 端末が失効している可能性がある。記録は続き、5分ごとに自動で確かめ直す。先に管理者へ端末の状態を確認する。失効していたら、新しいコードで登録し直す。前の登録の未送信分は送られず、PCに残る |
| 隔離件数が0でない | Serverが受け付けなかった記録。内容はPCに残る。`logs` と一緒に管理者へ知らせる。Server側が直ったら `RomLogger.cmd requeue` で送り直せる |
| コードが無効・期限切れ・使用済み | 新しいコードを発行する |
| 登録結果を確認できませんでした | 管理者が前回の端末を失効し、新しいコードを発行する |
| Serverの証明書を検証できません | URLとPCの時刻を確かめる。証明書の確認は無効にできない |
| 結果不明の変更があります | RomRaiderの選択項目を目で確かめてから「結果不明を確認済みにする…」を押す。続けて、Serverの管理者も `python -m product_v1.measurement.cli` の `resolve-unknown` で結果を確定する。それまで次の計画は届かない |
| 前の変更の結果がServerで未確定 | 同上。PCには確認する項目が無く、Serverの管理者の確定だけが必要 |

## 8. 遠隔の計測変更

既定は無効です。使うには、アプリのチェックに加えてServer側で計画の配送と端末を許可する必要があり、どちらも通常は無効です。実車で試すときは、所有者の許可のもとで Server の[停車受入手順](https://github.com/RomLogger-Project/RomLogger-Server/blob/main/docs/ops/m3_field_acceptance_remote_plan.md)に従います（W2）。

## 9. 配布とライセンス（所有者の判断が必要）

- `rrbridge.jar` は GPL（第2版またはそれ以降）の RomRaider と同じプロセスで動き、そのクラスを使います。人へ渡すときは GPL として扱い、ライセンス文と、そのZIPを作ったコミットの全ソースを入手できるようにします。ZIPには GPL 文、`NOTICE.txt`、ソースの場所とコミットを入れてあります。
- **このリポジトリには `LICENSE` がまだありません。** 自分のPCだけで使うなら急ぎませんが、公開・配布の前に、所有者がライセンス（GPL-2.0-or-later を推奨）を決めて追加してください。
- 配布したコミットは、ソースを求められる間、削除や非公開化をしないでください。
- `sqlite-jdbc.jar` は Apache-2.0 と BSD（2条項）です。jar内の原文をZIPへ写しています。RomRaider とは別のプロセスでだけ使います。
- RomRaider、Java、OpenPortドライバー、定義XMLは入れていません。
