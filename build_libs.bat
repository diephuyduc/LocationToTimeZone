@echo off
setlocal
cd /d "%~dp0"

if not exist "gradlew.bat" (
    echo [ERROR] Khong tim thay gradlew.bat tai thu muc goc: %CD%
    pause
    exit /b 1
)

echo ==========================================
echo Building :tzlookup:assembleRelease ...
echo ==========================================
call gradlew.bat :tzlookup:assembleRelease
if errorlevel 1 (
    echo.
    echo [ERROR] Build that bai! Kiem tra log phia tren.
    pause
    exit /b 1
)

set "AAR_SRC=tzlookup\build\outputs\aar\tzlookup-release.aar"
if not exist "%AAR_SRC%" (
    echo [ERROR] Khong tim thay file AAR tai: %AAR_SRC%
    pause
    exit /b 1
)

if not exist "libs" mkdir "libs"
copy /Y "%AAR_SRC%" "libs\tzlookup-release.aar" >nul
if errorlevel 1 (
    echo [ERROR] Khong the copy file sang thu muc libs\
    pause
    exit /b 1
)

echo.
echo [DONE] Build thanh cong!
echo File AAR da duoc copy ra: %CD%\libs\tzlookup-release.aar
for %%F in ("libs\tzlookup-release.aar") do echo Kich thuoc: %%~zF bytes
echo.
pause
