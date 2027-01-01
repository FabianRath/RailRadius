@echo off
rem Starts the RailRadius server and opens it in the browser. Double-click: full data. "start.bat dev": small dev data.
setlocal
set "URL=http://localhost:8080/"
set "HEALTH=http://localhost:8080/api/health"

powershell -NoProfile -Command "try { if ((Invoke-RestMethod -TimeoutSec 2 '%HEALTH%').status -eq 'UP') { exit 0 } } catch {}; exit 1"
if not errorlevel 1 (
    echo RailRadius is already running.
    start "" "%URL%"
    exit /b 0
)

set "PROFILE_ARG="
rem Full data only: a reload then parses just the zips of which something changed (parsed/ beside them)
set "KEEP_ARG=-Drailradius.gtfs.keep-parsed-feeds=true"
if /i "%~1"=="dev" (
    set "PROFILE_ARG=-Dspring-boot.run.profiles=dev"
    set "KEEP_ARG="
)
rem Same token as the dev profile, so Dev login works on the full data too. Safe locally: HostCheckFilter answers only
rem requests addressed to localhost, so other devices cannot reach the admin API.
if not defined RAILRADIUS_ADMIN_TOKEN set "RAILRADIUS_ADMIN_TOKEN=dev"

rem The server needs the search engine's library (#273): built or brought up to date first, which takes a second when
rem nothing changed. By Git's bash, found through git, as Windows's own bash.exe is WSL's.
cd /d "%~dp0"
set "BASH="
for /f "delims=" %%i in ('git --exec-path 2^>nul') do set "BASH=%%i/../../../bin/bash.exe"
"%BASH%" scripts/engine.sh build
if errorlevel 1 (
    echo The search engine could not be built: it needs Git and Rust, see README.md.
    pause
    exit /b 1
)

rem Opens the page once the server answers, so this window can keep showing the server log. Up without a timetable (503:
rem the server listens only once its load is over), it opens the page for the admin panel and says what to do. It ends
rem with this window (its parent process), or on the file below when the server stops with an error.
set "STOPPED=%TEMP%\railradius-stopped-%RANDOM%%RANDOM%"
start "" /min powershell -NoProfile -WindowStyle Hidden -Command ^
    "$me = Get-CimInstance Win32_Process -Filter ('ProcessId=' + $PID);" ^
    "$window = Get-Process -Id $me.ParentProcessId -ErrorAction Stop;" ^
    "while (-not $window.HasExited -and -not (Test-Path $env:STOPPED)) {" ^
    "  try { $status = (Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 '%HEALTH%').StatusCode }" ^
    "  catch { $status = [int]$_.Exception.Response.StatusCode };" ^
    "  if ($status -ne 200 -and $status -ne 503) { Start-Sleep 3; continue };" ^
    "  Start-Process '%URL%';" ^
    "  if ($status -eq 503) { $text = 'The server is running, but it could not load a timetable.'," ^
    "    '', 'In the page: Dev login (token: dev, or your RAILRADIUS_ADMIN_TOKEN), then Admin panel.'," ^
    "    'With GTFS zips in backend\data\gtfs: Tools, Rebuild from zips.'," ^
    "    'Without zips: download them under Feeds first.', 'Then reload the page.'," ^
    "    '', 'Or close the start window, run scripts/new-store.sh in Git Bash and start again.';" ^
    "    $null = (New-Object -ComObject WScript.Shell).Popup($text -join [char]10, 0, 'RailRadius', 4144) };" ^
    "  break };" ^
    "Remove-Item $env:STOPPED -ErrorAction SilentlyContinue"

cd /d "%~dp0backend"
echo Starting RailRadius. Close this window to stop the server.
rem Room to reload the full data in the admin panel while the old data is served.
call .\mvnw.cmd -q spring-boot:run %PROFILE_ARG% "-Dspring-boot.run.jvmArguments=-Xmx5g -XX:+UseCompactObjectHeaders %KEEP_ARG%"
if errorlevel 1 (
    type nul > "%STOPPED%"
    pause
    del "%STOPPED%"
)
