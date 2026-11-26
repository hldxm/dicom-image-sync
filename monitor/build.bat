@echo off
rem One-shot build: install frontend deps if missing, build frontend
rem (into src/main/resources/static), then package fat jar.
rem Usage: run build.bat in this directory. Output: target\sync-monitor.jar

cd /d "%~dp0frontend"
if not exist node_modules call npm install
rem Vite outDir 在 frontend 根之外（emptyOutDir 不生效），旧 hash 产物会一直堆积，
rem 每次构建前清掉 static 旧产物，防止 jar 越打越大
if exist "..\src\main\resources\static" rmdir /s /q "..\src\main\resources\static"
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
