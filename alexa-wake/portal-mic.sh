#!/system/bin/sh
# Local USB-provisioned watcher. No socket, audio capture, or automatic reboot.
set -u
PATH=/system/bin
umask 077
cd /data/local/tmp/portal-mic || exit 1
uid=$(pm list packages -U com.millennium | sed -n 's/^package:com\.millennium uid:\([0-9]*\)$/\1/p')
[ -n "$uid" ] || exit 1

state() {
    # The policy service tracks actual input handles; dumpsys audio can retain
    # stale sessions after a call. Unknown output must never trigger recovery.
    audio=idle
    owner=unknown
    normal=no
    inputs=no
    policy=$(dumpsys media.audio_policy | grep -e 'Phone state:' -e 'Inputs dump:' -e 'owner uid:' -e 'active count:')
    while read -r line; do
        case "$line" in
            'Phone state: AUDIO_MODE_NORMAL') normal=yes;;
            'Inputs dump:') inputs=yes;;
            *'owner uid:'*) owner=${line##* };;
            *'active count: 0') ;;
            *'active count:'*)
                if [ "$owner" = "$uid" ]; then audio=active; else echo busy; return; fi;;
        esac
    done <<EOF
$policy
EOF
    [ "$normal:$inputs" = yes:yes ] || { echo busy; return; }
    case "$audio" in active|idle) ;; *) echo busy; return;; esac
    stacks=$(am stack list)
    echo "$stacks" | grep -q 'com.immortal.launcher/.\{1,\}HomeActivity .*visible=true' || { echo away; return; }
    echo "$stacks" | grep -q 'com.millennium/.*HeyActivity' || { echo stopped; return; }
    if ! echo "$stacks" | grep -q 'com.millennium/.*HeyActivity bounds=\[0,0\]\[160,120\].*visible=true'; then
        echo undocked
        return
    fi
    [ "$audio" = idle ] || { echo listening; return; }
    dumpsys activity services VoiceBridgeService | grep -q 'isForeground=true' || { echo stopped; return; }
    appops get com.millennium RECORD_AUDIO | grep -q 'RECORD_AUDIO: allow' || { echo stopped; return; }
    echo stalled
}

safe() {
    [ "$(settings get global overlay_display_devices)" = '160x120/120' ] &&
    dumpsys power | grep -q 'mWakefulness=Awake' &&
    [ "$(state)" = "$1" ]
}

dock() {
    am start -n 'local.portal.dockhey/local.portal.alexawake.Wake$Dock' >/dev/null
}

case "${1:-}" in
    check) state; exit;;
    run) ;;
    *) exit 2;;
esac
exec 0<watch.sh
flock -n 0 || exit 1
echo $$ >watch.pid
last=unknown
count=0
retried=no
while [ ! -e stop ]; do
    current=$(state)
    if [ "$current" != "$last" ]; then
        count=0
        last=$current
        echo "$current" >status
    fi
    count=$((count+1))
    case "$current" in
        listening) [ "$count" -lt 3 ] || retried=no;;
        undocked)
            if [ "$count" = 3 ] && safe undocked; then
                echo "$(date) redock" >last-action
                dock
            fi;;
        stalled)
            if [ "$count" = 4 ] && [ "$retried" = no ] && safe stalled; then
                retried=yes
                echo "$(date) restart Hey" >last-action
                am force-stop com.millennium
                am start --display 0 -n com.millennium/.ui.HeyActivity >/dev/null
                sleep 6
                dock
            fi;;
    esac
    sleep 12
done
