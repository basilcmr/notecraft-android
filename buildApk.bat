@echo off
setlocal

title Building NoteCraft Android APK

:: Set environment variables for this build session
set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "ANDROID_HOME=C:\Users\basil\AppData\Local\Android\Sdk"
set "ANDROID_NDK_HOME=C:\Users\basil\AppData\Local\Android\Sdk\ndk\29.0.14206865"
set "PATH=%JAVA_HOME%\bin;%USERPROFILE%\.cargo\bin;%PATH%"

cd /d "D:\Programming\notecraft-android\apps\notecraft-android"

echo Starting NoteCraft Android release build (arm64-v8a)...
echo.
call gradlew.bat :app:assembleRelease "-Pnotecraft.abis=arm64-v8a"

if %ERRORLEVEL% neq 0 (
    echo.
    echo [ERROR] Build failed with exit code %ERRORLEVEL%.
    pause
    exit /b %ERRORLEVEL%
)

echo.
echo [SUCCESS] Build finished!
set "OUT_DIR=%CD%\app\build\outputs\apk\release"
echo Opening output folder: %OUT_DIR%
explorer "%OUT_DIR%"

pause