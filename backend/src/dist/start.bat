@echo off
rem Lance le backend Video Sniffer (http://127.0.0.1:8765).
rem Les options Spring Boot peuvent être ajoutées, ex. : start.bat --app.ffmpeg-path=C:\ffmpeg\bin\ffmpeg.exe
cd /d "%~dp0"
where java >nul 2>nul
if errorlevel 1 (
    echo Java 21 ou plus recent est requis : https://adoptium.net
    pause
    exit /b 1
)
java -jar video-sniffer.jar %*
if errorlevel 1 pause
