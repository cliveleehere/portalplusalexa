@echo off
setlocal
set "adb=adb"
if /i "%~1"=="stop" (
    %adb% shell touch /data/local/tmp/portal-mic/stop
    exit /b
)
if /i "%~1"=="status" (
    %adb% shell "cd /data/local/tmp/portal-mic && sh watch.sh check && cat status && ps -p $(cat watch.pid)"
    exit /b
)
if /i not "%~1"=="start" (
    echo Usage: PortalMic.cmd start ^| status ^| stop
    exit /b 1
)
%adb% shell "cd /data/local/tmp/portal-mic && rm -f stop && (nohup setsid /system/bin/sh watch.sh run </dev/null >watch.log 2>&1 &)"
