@echo off
REM FinalApp PC updater: downloads the newest version over this folder.
REM Put this file inside the finalapp-pc folder and double-click it.
cd /d %~dp0
echo Downloading newest FinalApp PC...
powershell -NoProfile -Command "Invoke-WebRequest -Uri 'https://raw.githubusercontent.com/ropikuronen/kitka/main/pc/finalapp-pc.zip' -OutFile 'update.zip'; Expand-Archive -Force 'update.zip' '.'; Remove-Item 'update.zip'"
echo.
echo Done. Now open chrome://extensions and click the reload arrow on FinalApp PC.
pause
