# Windows版 RomLogger の導入と日常操作

対象: 配布ZIP `romlogger-windows-w1-<sha>.zip` を使う人と、そのServerの管理者。
利用者向けの短い説明はZIP内の `README.txt`（元は `packaging/README-user.txt`）です。実機での受入は [w2_x270_acceptance.md](w2_x270_acceptance.md)（未実施）。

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

## 4. データの場所

`%LOCALAPPDATA%\RomLogger`（通常 `C:\Users\<利用者>\AppData\Local\RomLogger`）。

| 場所 | 内容 |
| --- | --- |
| `config.properties` | RomRaiderの場所、遠隔変更の有効・無効 |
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
| 登録時と違うECUのため記録していません | 車両を確かめる。同じ車両でECUを交換・書換したときだけ「このECUを許可…」を押す。別の車両なら、その車両のコードで登録し直す |
| 別のRomRaiderが記録中のため記録していません | 余分なRomRaiderを閉じる |
| 記録を保存できません | 空き容量を確かめる。直ると再開する |
| Server接続「未接続」 | 通信を確かめる。記録は続き、自動で送り直す |
| Server接続「再登録が必要です」 | 端末が失効している。記録は続く。新しいコードで登録し直す。前の登録の未送信分は送られず、PCに残る |
| 隔離件数が0でない | Serverが受け付けなかった記録。内容はPCに残る。`logs` と一緒に管理者へ知らせる |
| コードが無効・期限切れ・使用済み | 新しいコードを発行する |
| 登録結果を確認できませんでした | 管理者が前回の端末を失効し、新しいコードを発行する |
| Serverの証明書を検証できません | URLとPCの時刻を確かめる。証明書の確認は無効にできない |
| 結果不明の変更があります | RomRaiderの選択項目を目で確かめてから「結果不明を確認済みにする…」を押す |

## 8. 遠隔の計測変更

既定は無効です。使うには、アプリのチェックに加えてServer側の有効化が要ります。現行のServerは計画を「模擬端末」にだけ配るので、実車では動きません。実機での扱いは W2 で決めます。

## 9. 配布とライセンス（所有者の判断が必要）

- `rrbridge.jar` は GPL（第2版またはそれ以降）の RomRaider と同じプロセスで動き、そのクラスを使います。人へ渡すときは GPL として扱い、ライセンス文と、そのZIPを作ったコミットの全ソースを入手できるようにします。ZIPには GPL 文、`NOTICE.txt`、ソースの場所とコミットを入れてあります。
- **このリポジトリには `LICENSE` がまだありません。** 自分のPCだけで使うなら急ぎませんが、公開・配布の前に、所有者がライセンス（GPL-2.0-or-later を推奨）を決めて追加してください。
- 配布したコミットは、ソースを求められる間、削除や非公開化をしないでください。
- `sqlite-jdbc.jar` は Apache-2.0 と BSD（2条項）です。jar内の原文をZIPへ写しています。RomRaider とは別のプロセスでだけ使います。
- RomRaider、Java、OpenPortドライバー、定義XMLは入れていません。
