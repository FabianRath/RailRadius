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
if /i "%~1"=="dev" set "PROFILE_ARG=-Dspring-boot.run.profiles=dev"

rem Opens the page once the server answers, so this window can keep showing the server log.
start "" /min powershell -NoProfile -WindowStyle Hidden -Command "for ($i = 0; $i -lt 200; $i++) { try { if ((Invoke-RestMethod -TimeoutSec 2 '%HEALTH%').status -eq 'UP') { Start-Process '%URL%'; break } } catch {}; Start-Sleep 3 }"

cd /d "%~dp0backend"
echo Starting RailRadius. Close this window to stop the server.
call .\mvnw.cmd -q spring-boot:run %PROFILE_ARG% "-Dspring-boot.run.jvmArguments=-Xmx3g -XX:+UseCompactObjectHeaders"
if errorlevel 1 pause
