# Run with USB ADB connected. Ctrl+C stops monitoring. No scheduled task is installed.
param([string]$Serial, [switch]$AllowReboot, [switch]$CheckOnly)
$deviceArgs = @()
if ($Serial) { $deviceArgs = @('-s', $Serial) }
$ErrorActionPreference = 'Stop'

function Read-PortalShell([string]$Command) {
    $output = adb @deviceArgs shell $Command
    if ($LASTEXITCODE -ne 0) { throw "ADB disconnected or command failed: $Command" }
    return ($output -join "`n")
}

function Get-PortalMicState {
    $audio = Read-PortalShell 'dumpsys audio'
    $sessions = @($audio -split "`n" | Where-Object { $_ -match '^\s*session:\d+ -- source:' })
    if ($audio -notmatch 'RecordActivityMonitor dump' -or
        @($sessions | Where-Object { $_ -notmatch 'pack:com\.millennium\s' }).Count) { return 'Busy' }
    if ((Read-PortalShell 'dumpsys media.audio_policy') -notmatch 'Phone state: AUDIO_MODE_NORMAL') { return 'Busy' }
    if ((Read-PortalShell 'am stack list') -notmatch 'com.immortal.launcher/com.immortal.launcher.HomeActivity .*visible=true') { return 'Busy' }
    if ((Read-PortalShell 'dumpsys activity services VoiceBridgeService') -notmatch 'isForeground=true') { return 'Stopped' }
    $ops = Read-PortalShell 'appops get com.millennium RECORD_AUDIO'
    if ($ops -notmatch 'RECORD_AUDIO: allow;') { return 'Unknown' }
    if ($ops -match 'running') { return 'Recording' }
    if ($ops -notmatch 'duration=\+([\w]+)') { return 'Unknown' }
    # Active AppOps durations advance, even in a quiet room. Do not inspect audio.
    $duration = $Matches[1]
    Start-Sleep -Seconds 3
    $after = Read-PortalShell 'appops get com.millennium RECORD_AUDIO'
    if ($after -notmatch 'duration=\+([\w]+)') { return 'Unknown' }
    if ($Matches[1] -ne $duration) { return 'Recording' }
    if ($sessions.Count) { return 'Stale' }
    return 'Idle'
}

$failures = 0
$retried = $false
do {
    $state = Get-PortalMicState
    Write-Output "$(Get-Date -Format T) Hey: $state"
    if ($CheckOnly) { break }
    if ($state -in 'Idle','Stale') { $failures++ } else { $failures = 0 }
    if ($state -eq 'Recording') { $retried = $false }
    if ($failures -ge 3 -and (Get-PortalMicState) -eq $state) {
        if (!$retried) {
            Write-Output 'Restarting Hey and restoring the small display.'
            Read-PortalShell 'am force-stop com.millennium'
            Read-PortalShell 'am start --display 0 -n com.millennium/.ui.HeyActivity'
            Start-Sleep -Seconds 5
            Read-PortalShell 'am start -n local.portal.dockhey/local.portal.alexawake.Wake\$Dock'
            $retried = $true
            $failures = 0
        } else {
            if ($AllowReboot -and $state -eq 'Stale') {
                Write-Output 'Stale session persisted after restart. Rebooting once, then exiting.'
                adb @deviceArgs reboot
            } else { Write-Warning 'Hey did not recover. Check the Portal and reboot if needed.' }
            break
        }
    }
    Start-Sleep -Seconds 12
} while ($true)

