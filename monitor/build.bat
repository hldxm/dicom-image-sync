@echo off
rem One-shot build: install locked frontend deps, build frontend
rem (into src/main/resources/static), then package fat jar.
rem Usage: run build.bat in this directory. Output: target\sync-monitor.jar

cd /d "%~dp0frontend"
call npm ci
if errorlevel 1 goto :fail
call npm run build
if errorlevel 1 goto :fail

cd /d "%~dp0"
call mvn clean package -DskipTests
if errorlevel 1 goto :fail

echo.
echo [OK] target\sync-monitor.jar
exit /b 0

:fail
echo.
echo [FAIL] build failed, see log above
exit /b 1
