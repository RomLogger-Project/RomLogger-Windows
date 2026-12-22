# 配布ZIPを、空白・括弧・日本語を含む場所へ展開し、RomLogger.cmd から実際の Java 8 x86 で動かす（GitHub Actions 用）。
# RomRaider は試験用に作ったもの。C:\Program Files (x86)\RomRaider が既にあるPCでは実行を拒む。
param(
  [Parameter(Mandatory)][string]$Zip,
  [Parameter(Mandatory)][string]$RomRaider,   # build-romraider.sh <src> <dir> 32
  [Parameter(Mandatory)][string]$Jre,         # Java 8 x86
  [Parameter(Mandatory)][string]$FakeHome,    # build-fake-ecu.sh の home
  [Parameter(Mandatory)][string]$ProbeClasses # LaunchProbe.java をコンパイルした場所
)
$ErrorActionPreference = 'Stop'
$installed = 'C:\Program Files (x86)\RomRaider'
if (Test-Path $installed) { throw 'RomRaider is installed on this PC; run this test on a CI runner only' }
$root = 'C:\RomLogger 試験 (W1)'
if (Test-Path $root) { throw "$root already exists" }
$env:LOCALAPPDATA = "$root\利用者 データ"
New-Item -ItemType Directory $env:LOCALAPPDATA | Out-Null
$started = @()

function Pass($name, $detail) { Write-Host "[PASS] ${name}: $detail"; if ($env:GITHUB_STEP_SUMMARY) { Add-Content $env:GITHUB_STEP_SUMMARY "| $name | PASS | $detail |" } }
function Check($ok, $message) { if (-not $ok) { throw "FAIL: $message" } }
# エクスプローラーのダブルクリックと同じ cmd /c ""..."" で起動する。子（javaw）の終了は待たない
function Cmd([string]$Arguments) {
  $log = "$env:RUNNER_TEMP\romlogger-cmd.log"
  $p = Start-Process $env:ComSpec -ArgumentList "/d /c `"`"$bat`" $Arguments > `"$log`" 2>&1`"" -PassThru -WindowStyle Hidden
  $null = $p.Handle
  if (-not $p.WaitForExit(90000)) { $p.Kill($true); throw "FAIL: RomLogger.cmd $Arguments did not finish" }
  return @{ Code = $p.ExitCode; Text = [string](Get-Content $log -Raw) }
}
function WaitFor($what, $seconds, [scriptblock]$probe) {
  $end = (Get-Date).AddSeconds($seconds)
  while ((Get-Date) -lt $end) { $r = & $probe; if ($r) { return $r }; Start-Sleep -Milliseconds 500 }
  throw "FAIL: timeout: $what"
}

if ($env:GITHUB_STEP_SUMMARY) { Add-Content $env:GITHUB_STEP_SUMMARY "`n| Windows package (Java 8 x86) | | |`n| --- | --- | --- |" }
try {
  $hash = (Get-FileHash $Zip -Algorithm SHA256).Hash.ToLower()
  Check ((Get-Content "$Zip.sha256" -Raw).StartsWith($hash)) 'sha256 file does not match'
  Expand-Archive -LiteralPath $Zip -DestinationPath $root
  $bat = "$root\RomLogger\RomLogger.cmd"
  Check (Test-Path -LiteralPath $bat) 'RomLogger.cmd is missing'

  # E2: RomRaider が無い
  $r = Cmd status
  Check ($r.Code -eq 2 -and $r.Text -match 'E2') "expected E2, got $($r.Code) $($r.Text)"
  # E3: Java が無い
  Copy-Item $RomRaider $installed -Recurse
  $r = Cmd status
  Check ($r.Code -eq 2 -and $r.Text -match 'E3') "expected E3, got $($r.Code) $($r.Text)"
  # E1: 一部だけ取り出した
  $part = "$root\一部"; New-Item -ItemType Directory $part | Out-Null; Copy-Item -LiteralPath $bat $part
  $full = $bat; $bat = "$part\RomLogger.cmd"; $r = Cmd status; $bat = $full
  Check ($r.Code -eq 2 -and $r.Text -match 'E1') "expected E1, got $($r.Code) $($r.Text)"
  Pass 'error messages' 'E1, E2, E3 are reported with exit code 2'

  Copy-Item $Jre "$installed\runtime" -Recurse
  $version = & "$installed\runtime\bin\java.exe" -XshowSettings:properties -version 2>&1 | Out-String
  Check ($version -match 'sun\.arch\.data\.model = 32' -and $version -match 'java\.version = 1\.8\.') 'runtime is not Java 8 x86'

  $r = Cmd status
  Check ($r.Code -eq 0) "status failed: $($r.Text)"
  $r = Cmd selftest
  Check ($r.Code -eq 0) "selftest (DPAPI, SQLite) failed: $($r.Text)"
  Pass 'console start' 'status and selftest (DPAPI round trip, SQLite) in the default RomRaider folder, non-ASCII path'

  # 保存済みの場所（Java properties の書式）を優先する
  # Java 8 自身は、Windows の言語（ANSI）で表せない場所からは起動できない（rt.jar を開けない）。CIは英語版で日本語を表せないため é で確かめる
  $moved = "C:\RomRaider é (moved)"
  Check (-not (Test-Path -LiteralPath $moved)) "$moved already exists"
  Move-Item $installed $moved
  $config = "$env:LOCALAPPDATA\RomLogger\config.properties"
  New-Item -ItemType Directory (Split-Path $config) -Force | Out-Null
  $escaped = -join ($moved.ToCharArray() | ForEach-Object { if ([int]$_ -gt 126) { '\u{0:X4}' -f [int]$_ } elseif ($_ -in '\', ':') { "\$_" } else { "$_" } })
  [IO.File]::WriteAllText($config, "romraider.dir=$escaped`r`nagent.port=18775`r`n")
  $r = Cmd status
  Check ($r.Code -eq 0) "saved RomRaider folder was not used: $($r.Text)"
  Pass 'saved folder' 'romraider.dir with spaces, parentheses and a non-ASCII letter'
  Move-Item $moved $installed
  [IO.File]::WriteAllText($config, "agent.port=18775`r`n")

  # 画面
  $r = Cmd ''
  Check ($r.Code -eq 0) "RomLogger.cmd failed: $($r.Text)"
  $window = WaitFor 'RomLogger window' 60 { Get-Process javaw -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -eq 'RomLogger' } }
  $started += $window.Id
  Check ($window.Path -eq "$installed\runtime\bin\javaw.exe") "unexpected Java: $($window.Path)"
  Start-Sleep 2
  [void]$window.CloseMainWindow()
  Check ($window.WaitForExit(20000)) 'the window did not close'
  Pass 'window' 'opened by RomLogger.cmd without a console argument, closed normally'

  # RomRaider 本体を「RomRaiderを起動」と同じ処理で開き、エージェントの応答を見る（合成の指定つき、ECUには接続しない）
  $shell = New-Object -ComObject Scripting.FileSystemObject
  $env:ROMLOGGER_HOME_SHORT = $shell.GetFolder("$root\RomLogger").ShortPath
  $env:ROMLOGGER_LOCALAPPDATA_SHORT = $shell.GetFolder($env:LOCALAPPDATA).ShortPath
  $env:ROMLOGGER_ROMRAIDER_DIR = $installed
  Write-Host "short names: $env:ROMLOGGER_HOME_SHORT | $env:ROMLOGGER_LOCALAPPDATA_SHORT"
  $env:JAVA_TOOL_OPTIONS = "-Dromlogger.source=synthetic -Duser.home=$FakeHome"
  Push-Location -LiteralPath "$root\RomLogger"
  & "$installed\runtime\bin\java.exe" -cp "$ProbeClasses;romlogger-app.jar;sqlite-jdbc.jar" net.neristal.rrbridge.app.LaunchProbe
  $code = $LASTEXITCODE
  Pop-Location
  $env:JAVA_TOOL_OPTIONS = ''
  Check ($code -eq 0) 'Launcher failed'
  $started += WaitFor 'RomRaider process' 30 { (Get-CimInstance Win32_Process -Filter "Name='javaw.exe'" | Where-Object { $_.CommandLine -match 'RomRaider\.jar' }).ProcessId }
  $token = (Get-Content -LiteralPath "$env:LOCALAPPDATA\RomLogger\control.token" -Raw).Trim()
  $status = WaitFor 'agent API ready' 120 {
    try { $s = Invoke-RestMethod 'http://127.0.0.1:18775/v1/status' -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 5; if ($s.ready) { $s } } catch { $null }
  }
  Check ($status.source_kind -eq 'synthetic') 'the test run is not marked synthetic'
  $r = Cmd testdata
  Check ($r.Code -eq 1) "testdata must refuse without a registration: $($r.Text)"
  Pass 'RomRaider with the agent' "agent $($status.agent_version) loaded from the non-ASCII folder on Java 8 x86"
}
finally {
  $env:JAVA_TOOL_OPTIONS = ''
  $started | Where-Object { $_ } | ForEach-Object { Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue }
  Get-ChildItem -LiteralPath "$env:LOCALAPPDATA\RomLogger\logs" -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "--- $($_.Name)"; Get-Content -LiteralPath $_.FullName -Tail 20 }
}
