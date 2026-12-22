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
rem Same token as the dev profile, so Dev login works on the full data too. Safe locally: HostCheckFilter answers only
rem requests addressed to localhost, so other devices cannot reach the admin API.
if not defined RAILRADIUS_ADMIN_TOKEN set "RAILRADIUS_ADMIN_TOKEN=dev"

rem Opens the page once the server answers, so this window can keep showing the server log.
start "" /min powershell -NoProfile -WindowStyle Hidden -Command "for ($i = 0; $i -lt 200; $i++) { try { if ((Invoke-RestMethod -TimeoutSec 2 '%HEALTH%').status -eq 'UP') { Start-Process '%URL%'; break } } catch {}; Start-Sleep 3 }"

cd /d "%~dp0backend"
rem Room to reload the full data in the admin panel; two zips at a time instead of four keep it within 5 GB.
echo Starting RailRadius. Close this window to stop the server.
call .\mvnw.cmd -q spring-boot:run %PROFILE_ARG% "-Dspring-boot.run.jvmArguments=-Xmx5g -XX:+UseCompactObjectHeaders -Drailradius.gtfs.parse-threads=2"
if errorlevel 1 pause
