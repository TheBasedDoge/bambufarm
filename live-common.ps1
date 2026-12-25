<#
.SYNOPSIS
    Shared by update-live.ps1 and install-live.ps1: messages, questions, and starting and stopping the app.
.DESCRIPTION
    The docker functions work on the farm in the current folder.
#>

function Step($msg) { Write-Host "`n== $msg ==" -ForegroundColor Cyan }
function Ok($msg)   { Write-Host "   $msg" -ForegroundColor Green }
function Info($msg) { Write-Host "   $msg" }
function Warn($msg) { Write-Host "   $msg" -ForegroundColor Yellow }

# A reason to stop that isn't a fault: shown without the red.
class StopQuietly : System.Exception { StopQuietly([string]$m) : base($m) { } }

# Runs a native command without letting its stderr become a terminating error (see deploy.ps1). Returns stdout as
# strings; the exit code is in $LASTEXITCODE. Take one line with @(...)[0], not with Select-Object -First: that ends the
# pipeline early, which can kill the command and leave a wrong exit code.
function Invoke-Native([scriptblock]$Command) {
    & {
        $ErrorActionPreference = 'Continue'
        & $Command 2>$null
    } | ForEach-Object { "$_" }
}

function Read-Choice([string]$Prompt, [string[]]$Keys) {
    while ($true) {
        $a = Read-Host "   $Prompt"
        # No console to answer from: don't loop, and don't guess.
        if ($null -eq $a) { throw [StopQuietly]::new('No answer. Nothing was changed.') }
        $a = $a.Trim().ToUpper()
        if ($a -and $Keys -contains $a.Substring(0, 1)) { return $a.Substring(0, 1) }
    }
}

function Get-AppState {
    $s = @(Invoke-Native { docker compose ps --all --format '{{.State}}' bambuweb })[0]
    # An error must not read as "not running": that would skip the check for running prints.
    if ($LASTEXITCODE -ne 0) { throw "Docker did not say whether the app is running (folder: $(Get-Location))." }
    if ($s) { $s.Trim() } else { 'missing' }
}

function Stop-App {
    # Quiet, because Windows PowerShell writes docker's progress lines to the log as red errors.
    # More than once: an app that keeps crashing is being restarted by Docker, and one stop can fall between two starts.
    for ($try = 1; $try -le 5; $try++) {
        Invoke-Native { docker compose --progress quiet stop bambuweb } | Out-Null
        if ((Get-AppState) -notin 'running', 'restarting') { return }
        Start-Sleep -Seconds 2
    }
    throw 'The app did not stop.'
}

# Starts the app and waits until it answers. True or false; never throws.
function Start-App {
    for ($try = 1; $try -le 3; $try++) {
        # From the second try on with a fresh container: one left over from a version that couldn't start can
        # refuse to start again. Everything worth keeping is in the farm folder, not in the container.
        $fresh = @(if ($try -gt 1) { '--force-recreate' })
        $out = & {
            $ErrorActionPreference = 'Continue'
            docker compose --progress quiet up -d @fresh bambuweb 2>&1
        } | ForEach-Object { "$_" }
        if ($LASTEXITCODE -eq 0) { break }
        Warn "Docker could not start the app: $($out | Select-Object -Last 1)"
        if ($try -eq 3) { return $false }
        Start-Sleep -Seconds 3
    }
    return Wait-App
}

# Waits until the app answers and keeps answering. One answer isn't proof: a version that crashes right after
# starting, or the last moments of the one being replaced, answers once too.
function Wait-App {
    $deadline = (Get-Date).AddSeconds(180)
    $good = 0
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 3
        # Same probe as deploy.ps1: any HTTP status means the app is serving. wget reports it on stderr.
        $probe = & {
            $ErrorActionPreference = 'Continue'
            docker compose exec -T nginx wget -S -q -O /dev/null -T 5 http://bambuweb:8080/ 2>&1
        } | Out-String
        $state = try { Get-AppState } catch { 'unknown' }
        $good = if ($probe -match 'HTTP/\d' -and $state -eq 'running') { $good + 1 } else { 0 }
        if ($good -ge 3) { return $true }
    }
    return $false
}
