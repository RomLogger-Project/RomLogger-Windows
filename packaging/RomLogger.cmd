@echo off
rem RomLogger starter. ASCII only, CRLF. No administrator rights needed.
rem   RomLogger.cmd            start the window
rem   RomLogger.cmd status ... run one CLI command in this console
rem All jar paths below are relative to this folder: Java 8 reads its command line in the
rem ANSI code page, so an absolute path with other characters would be lost.
setlocal EnableExtensions DisableDelayedExpansion
set "PS=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
set "CONSOLE="
if not "%~1"=="" set "CONSOLE=1"

rem Short (8.3) names for the RomRaider command line, see WindowsPath.java. Read before "cd".
set "ROMLOGGER_HOME_SHORT=%~sdp0"
for %%I in ("%LOCALAPPDATA%") do set "ROMLOGGER_LOCALAPPDATA_SHORT=%%~sI"
cd /d "%~dp0" 2>nul
if errorlevel 1 goto e_files
for %%F in (romlogger-app.jar rrbridge.jar sqlite-jdbc.jar) do if not exist ".\%%F" goto e_files

rem 1) folder saved by the app. Java properties escapes are undone here; a non-ASCII folder is
rem    passed on by its short (8.3) name because this pipe uses the console code page.
set "RR="
set "ROMLOGGER_CFG=%LOCALAPPDATA%\RomLogger\config.properties"
if not exist "%ROMLOGGER_CFG%" goto defaults
for /f "usebackq delims=" %%I in (`%PS% -NoProfile -NonInteractive -Command "$m=[regex]::Match([IO.File]::ReadAllText($env:ROMLOGGER_CFG),'(?m)^romraider\.dir=(.+?)\r?$'); if($m.Success){$p=[regex]::Unescape($m.Groups[1].Value); if($p -match '[^\x20-\x7e]'){$p=(New-Object -ComObject Scripting.FileSystemObject).GetFolder($p).ShortPath}; [Console]::Out.WriteLine($p)}" 2^>nul`) do set "RR=%%I"
if not defined RR goto defaults
if exist "%RR%\RomRaider.jar" if exist "%RR%\runtime\bin\javaw.exe" goto found

:defaults
rem 2) standard install folders. One without the bundled Java is skipped, another may have it.
set "NOJAVA="
set "RR=C:\Program Files (x86)\RomRaider"
if exist "%RR%\RomRaider.jar" if exist "%RR%\runtime\bin\javaw.exe" goto found
if exist "%RR%\RomRaider.jar" set "NOJAVA=1"
set "RR=C:\Program Files\RomRaider"
if exist "%RR%\RomRaider.jar" if exist "%RR%\runtime\bin\javaw.exe" goto found
if exist "%RR%\RomRaider.jar" set "NOJAVA=1"
if defined CONSOLE if defined NOJAVA goto e_runtime
if defined CONSOLE goto e_romraider

rem 3) ask
set "RR="
echo Select the RomRaider folder in the dialog.
for /f "usebackq delims=" %%I in (`%PS% -NoProfile -STA -Command "Add-Type -AssemblyName System.Windows.Forms; $d=New-Object System.Windows.Forms.FolderBrowserDialog; $d.ShowNewFolderButton=$false; $d.Description=[regex]::Unescape('RomRaider \u306e\u30d5\u30a9\u30eb\u30c0\u30fc\uff08RomRaider.jar \u304c\u3042\u308b\u5834\u6240\uff09\u3092\u9078\u3093\u3067\u304f\u3060\u3055\u3044\u3002'); if($d.ShowDialog() -eq 'OK'){$p=$d.SelectedPath; if($p -match '[^\x20-\x7e]'){$p=(New-Object -ComObject Scripting.FileSystemObject).GetFolder($p).ShortPath}; [Console]::Out.WriteLine($p)}" 2^>nul`) do set "RR=%%I"
if not defined RR goto e_romraider
if not exist "%RR%\RomRaider.jar" goto e_romraider

:found
if not exist "%RR%\runtime\bin\javaw.exe" goto e_runtime
rem The app saves this folder as romraider.dir in config.properties.
set "ROMLOGGER_ROMRAIDER_DIR=%RR%"
if defined CONSOLE goto console
start "" "%RR%\runtime\bin\javaw.exe" -jar romlogger-app.jar
exit /b 0

:console
"%RR%\runtime\bin\java.exe" -jar romlogger-app.jar %*
exit /b %ERRORLEVEL%

:e_files
set "CODE=E1"
set "EN=Files are missing. Extract the whole ZIP to a local folder first."
set "ROMLOGGER_MSG=E1: \u5fc5\u8981\u306a\u30d5\u30a1\u30a4\u30eb\u304c\u3042\u308a\u307e\u305b\u3093\u3002ZIP\u3092\u3059\u3079\u3066\u5c55\u958b\u3057\u3066\u304b\u3089\u3001PC\u5185\u306e\u30d5\u30a9\u30eb\u30c0\u30fc\u3067 RomLogger.cmd \u3092\u958b\u3044\u3066\u304f\u3060\u3055\u3044\u3002"
goto fail
:e_romraider
set "CODE=E2"
set "EN=RomRaider was not found. Install RomRaider or select the folder that contains RomRaider.jar."
set "ROMLOGGER_MSG=E2: RomRaider \u304c\u898b\u3064\u304b\u308a\u307e\u305b\u3093\u3002RomRaider \u3092\u30a4\u30f3\u30b9\u30c8\u30fc\u30eb\u3059\u308b\u304b\u3001RomRaider.jar \u304c\u3042\u308b\u30d5\u30a9\u30eb\u30c0\u30fc\u3092\u9078\u3093\u3067\u304f\u3060\u3055\u3044\u3002"
goto fail
:e_runtime
set "CODE=E3"
set "EN=runtime\bin\javaw.exe was not found in the RomRaider folder. Use the RomRaider installer that includes Java."
set "ROMLOGGER_MSG=E3: RomRaider \u306e\u30d5\u30a9\u30eb\u30c0\u30fc\u306b Java\uff08runtime \u30d5\u30a9\u30eb\u30c0\u30fc\uff09\u304c\u3042\u308a\u307e\u305b\u3093\u3002Java \u540c\u68b1\u7248\u306e RomRaider \u3092\u5165\u308c\u3066\u304f\u3060\u3055\u3044\u3002"
goto fail

:fail
echo [RomLogger %CODE%] %EN% 1>&2
if defined CONSOLE exit /b 2
%PS% -NoProfile -STA -Command "Add-Type -AssemblyName System.Windows.Forms; [void][System.Windows.Forms.MessageBox]::Show([regex]::Unescape($env:ROMLOGGER_MSG),'RomLogger',0,16)"
exit /b 2
