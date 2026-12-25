# W2: X270 実機での受入手順（一部実施）

> **2026-12-22: 段階1〜3を実施し、期待どおりでした（結果は末尾）。段階4〜7は NOT RUN です。** X270・実車・本番Serverに触れるので、始める前に所有者（zawa）の明示の許可が必要です。W1 の合成試験が通ったことは、許可の代わりになりません。

読むだけの確認です。ECU書込、ROM読書込、DTC消去、リセット、OpenPortのファームウェア更新は行いません。RomRaider本体（`C:\Program Files (x86)\RomRaider`）は変更しません。

## 中止の条件（どの段階でも）

次のどれかが起きたら、アプリと RomRaider を閉じ、イグニッションをOFFにして「7. 元に戻す」へ進みます。

- 警告灯の点灯、エンジンの不調、メーターの異常
- RomRaider が固まる、または以前の起動方法でもつながらない
- 別の車両名・別のECU IDのデータが Server に入った
- 手順の「期待する結果」と違い、理由がその場で分からない

走行中は操作しません。停車し、換気のよい場所で行います。バッテリー電圧にも注意します。

## 0. 許可と準備

所有者が次を確認し、日付とともに Issue に記録します。

- [ ] X270 への導入
- [ ] 停車中の実ECU読取
- [ ] 接続先の Server（まず隔離したServer。本番は別に許可）
- [ ] 段階6だけ: 遠隔の計測変更。Server の[停車受入手順](https://github.com/RomLogger-Project/RomLogger-Server/blob/main/docs/ops/m3_field_acceptance_remote_plan.md)に従い、許可した端末1台だけに、受入の間だけ計画の配送を有効にする（画面やCLIでは「simulated」と表示されるが、Server側の手順書では「計画配送を許可した端末」という意味）

使うZIPの名前、SHA256、`BUILD-INFO.txt` のコミットを控えます。

## 1. 今の環境を控える

1. RomRaider と RRBridge（旧PoC）を閉じます。
2. PowerShell で退避します。コピーだけで、元のファイルは変えません。

```powershell
$to = "$env:USERPROFILE\Documents\OpenPortWork\backup-w2-$(Get-Date -Format yyyyMMdd-HHmm)"
New-Item -ItemType Directory $to | Out-Null
Copy-Item "$env:USERPROFILE\.RomRaider" "$to\dot-RomRaider" -Recurse
Copy-Item "$env:USERPROFILE\Documents\OpenPortWork\RRBridge" "$to\RRBridge" -Recurse
Get-FileHash "C:\Program Files (x86)\RomRaider\RomRaider.jar" | Tee-Object "$to\romraider-hash.txt"
```

- 期待する結果: `$to` に2つのフォルダーとハッシュが残る。
- 中止: コピーでエラーが出た、または空き容量が 2GB 未満。

## 2. 展開と起動

1. `Get-FileHash` でZIPの SHA256 を配布元の値と比べます。
2. ZIPを `C:\Users\zawa\Documents\RomLogger` などへ展開し、`RomLogger.cmd` を開きます。
3. 画面から RomRaider を起動します。**OpenPortはまだ挿しません。**

- 期待する結果: アプリの画面と、いつもの RomRaider Logger が開く。`C:\Program Files (x86)\RomRaider` の中は変わらない（RomRaider.jar のハッシュが同じ）。
- 中止: ハッシュの不一致、管理者権限の要求、`E1`〜`E3` のエラーが案内どおりにしても直らない。

## 3. 合成データで確認（車両なし）

1. 試験用の車両を Server に作り、ペアリングコードを発行します。**実車の車両には登録しません。**
2. アプリで登録し、画面から RomRaider を起動します（計測は始めません）。
3. 展開したフォルダーで `RomLogger.cmd testdata` を実行します（合成の計測100件）。

- 期待する結果: 未送信が0になり、Web Consoleに `synthetic` の記録が同じ件数で出る。
- 中止: 件数が合わない、または `ecu` と表示される。

## 4. 停車中の実ECU読取

1. RomRaider を閉じ、実車の車両で発行したコードで登録し直します（計測中は登録し直せません）。
2. OpenPortを挿し、イグニッションON（エンジン停止）、RomRaider で8項目程度を選び、接続して5分記録します。
3. 問題がなければアイドリングで5分記録します。

- 期待する結果: ECU IDが `2F04785006`。`記録中` の表示。取得速度が旧環境の目安（8項目で約8Hz、最低2Hz）に近い。値がRomRaiderの画面と合う。
- 中止: 別のECU ID、2Hz未満が続く、通信エラーが増え続ける。

## 5. 送信と通信断

1. 記録を続けたまま Wi-Fi を2分切り、戻します。
2. 記録中にアプリだけを閉じ、もう一度開きます。
3. RomRaider の接続を止め、未送信が0になるまで待ちます。

- 期待する結果: 切断中も RomRaider と記録は止まらない。復帰後に未送信が0になる。Server側で同じ run の sequence が 0 から連続し、重複がない。
- 中止: 記録が止まる、欠けや重複がある、「再登録が必要」が出る。

## 6. 遠隔の計測変更

段階0の許可がある場合だけ行います。停車・アイドリングのままです。

1. アプリで遠隔変更を有効にします（既定は無効）。
2. 今の計測と1〜2項目だけ違う計画を1件作り、承認して発行します。
3. 続けてもう1件、元の項目に戻す計画を発行します。

- 期待する結果: 発行から10秒以内に新しい項目の観測が入る。同じ run のまま segment が変わる。Serverの表示が application=`verified`、quality=`observed`。
- 中止: 項目が戻らない、記録が止まる、結果が `unknown`。`unknown` のときは再発行せず、実際の選択項目を画面で確かめます。

終わったら、アプリの遠隔変更を無効に戻し、Server側も手順書どおり配送の設定と端末の許可を元に戻します。

## 7. 元に戻す

1. アプリと RomRaider を閉じます。
2. 展開した RomLogger フォルダーを消します。
3. いつものショートカット、または旧 `RRBridge\start-romraider-with-bridge.bat` で起動できることを確かめます。
4. RomRaider の設定が変わっていたら、段階1の `dot-RomRaider` を `%USERPROFILE%\.RomRaider` へ戻します。
5. 使わない端末は Server 側で失効します。

記録（`%LOCALAPPDATA%\RomLogger`）は確認が終わるまで消しません。

- 期待する結果: 旧環境が段階1の前と同じに動く。

## 記録すること

ZIPのSHA256、各段階の開始・終了時刻、期待どおりだったか、取得速度、run_id、画面の写し（トークン・コード・位置情報を写さない）。1つでも行っていない段階は NOT RUN と書きます。

## 実施結果

### 2026-12-22（ZIP `4d46e39`、SHA-256 `7bab58f3…d5969`、OpenPort・ECUは未接続）

所有者が同日、X270の操作と受入の実施を許可。段階3は、今のServerに試験用の車両を作って行うと決定。

| 段階 | 結果 | 内容 |
| --- | --- | --- |
| 0 状況 | 期待どおり | Windows 10 Home 22H2 日本語（ANSI 932）、同梱Java は Zulu 1.8.0_504 32bit、ポート18775は空き |
| 1 退避 | 期待どおり | `.RomRaider` 3ファイル、`RRBridge` 64ファイル。件数と合計サイズがコピー元と一致（ファイルごとのハッシュは比べていない） |
| 2 展開と起動 | 期待どおり（表示の不具合1件） | ハッシュ一致。`selftest` は4項目OK。画面のボタンから RomRaider Logger v1.1.0 が開き、`status` は「未登録のため記録していません」。`RomRaider.jar` のハッシュは前後で同じ |
| 3 合成データ | 修正版で期待どおり | 最初の版は登録が Server の手前で拒否された（下の不具合2）。修正版 `d349303` でやり直し、下の表のとおり |
| 4〜7 | NOT RUN | - |

段階3（修正版 `d349303`、SHA-256 `dcbdde47…a734`、本番Server、試験用の車両「W2受入 合成」）:

| 確認 | 結果 |
| --- | --- |
| 登録 | 11:54:29 UTC に成功。登録前でも画面の「記録」が正しく出ることも確認（不具合1の修正） |
| 送信 | `testdata` を11:55:08 UTC に1回。run `bb308020-0cae-46f9-b203-9573b6b9d2d0`。30秒後に送信済み102、未送信0、隔離0、エラーなし |
| Server側の照合（読み取りのみ） | 観測100件とイベント2件。sequence は0〜99で連続、重複0。102件すべて `synthetic`、`ecu` は0件。全観測に3項目あり。run は1件、端末は1台 |
| 計測から受信までの差 | 観測100件で最小1.60秒、中央2.40秒、最大3.20秒（端末とServerの時計の差を含む） |
| 終了後 | `RomRaider.jar` のハッシュは最初と同じ |

- 不具合1: 未登録の間、画面の「記録」が、RomRaider の起動後も「起動していません」のままだった。登録前は状態を取得していなかったため。修正済み（この版より後のZIPに入る）。
- 不具合2: アプリの通信が Java 標準の User-Agent のままで、Server の手前の Cloudflare に 403（error code 1010）で拒否される。X270 から `/health` を読み、Java 標準の名乗りでは 403、`RomLogger/1.0.0` では 200 になることを確認。全通信で `RomLogger-Windows/<版>` と名乗るように修正。Cloudflare の設定は変えていない。
- RomRaider は終了時に `.RomRaider\profile_backup.xml` と `rr_system.log` を更新した。`settings.xml` は変わっていない。
- Claudeアプリから起動した RomLogger は、データを通常の `%LOCALAPPDATA%\RomLogger` ではなくClaudeアプリ専用の領域に保存した。登録と確認は、利用者が自分で開いた RomLogger と通常のターミナルで行う。
