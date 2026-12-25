<#
.SYNOPSIS
    One-click updater for the live Docker farm, with a backup before and an undo after.

.DESCRIPTION
    Wraps build.ps1 and deploy.ps1, which still do the building and the deploying. In order:

      1. Checks Docker, the farm folder and the disk before touching anything.
      2. Shows what would change, and asks.
      3. Builds the new version with build.ps1 while the farm keeps running. A failed build or test stops here,
         with the farm untouched.
      4. Asks the farm which prints are running. If one is about to finish it offers to wait: a print that ends
         while the app is restarting can be missing from History.
      5. Stops the app and backs up the jar, the settings and the data files to <farm folder>\update-backups.
      6. Runs deploy.ps1 -SkipBuild, which copies the jar, starts the app and checks that it answers.
      7. If the new version doesn't come up, puts the old jar back and starts that.

    It replaces bambu-web.jar and BUILD.txt and nothing else. data\ (with .env), compose.yml, the certificates and
    the camera files are only read, for the backup.

    Run without build files next to it (a setup kit made by install-live.ps1 -MakeKit) it skips the build and
    installs the jar from the kit.

.PARAMETER Setup
    Remember the farm folder (prod-path.txt) and put "Update BambuFarm" and "Undo BambuFarm update" on the desktop.

.PARAMETER Undo
    Go back to the version that ran before the last update. The data stays as it is now. Running it again returns
    to the newer version.

.PARAMETER SkipBuild
    Install the jar already in bambu\target.

.PARAMETER SafeMinutes
    A print with this many minutes left or fewer counts as about to finish. Default 15.

.PARAMETER Yes
    Don't ask anything. Stops, with nothing changed, if a print is about to finish or that can't be checked.

.PARAMETER ProdPath
    The farm folder, for this run. With -Setup it is remembered.

.EXAMPLE
    .\update-live.ps1 -Setup -ProdPath C:\Bambu-Farm-Data\bambu-liveview
.EXAMPLE
    .\update-live.ps1
.EXAMPLE
    .\update-live.ps1 -Undo
#>
[CmdletBinding()]
param(
    [switch]$Setup,
    [switch]$Undo,
    [switch]$SkipBuild,
    [int]$SafeMinutes = 15,
    [switch]$Yes,
    [string]$ProdPath
)

. "$PSScriptRoot\bambufarm-common.ps1"
. "$PSScriptRoot\live-common.ps1"

$ErrorActionPreference = 'Stop'
if (Test-Path variable:PSNativeCommandUseErrorActionPreference) {
    $PSNativeCommandUseErrorActionPreference = $false
}

$KeepBackups = 5
$jarNew      = Join-Path $PSScriptRoot 'bambu\target\bambu-web.jar'
$buildInfo   = Join-Path $PSScriptRoot 'dist\BUILD.txt'
$canBuild    = Test-Path -LiteralPath (Join-Path $PSScriptRoot 'pom.xml')

function Get-Sha([string]$Path) { (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLower() }

# "commit" and "built" from a BUILD.txt, but only if it describes the jar next to it. A jar copied by hand or by
# deploy.ps1 alone leaves an old BUILD.txt behind, and that must not be reported as what is running.
function Get-Installed([string]$Folder) {
    $r = [pscustomobject]@{ Commit = $null; Text = 'unknown version' }
    $jar = Join-Path $Folder 'bambu-web.jar'
    $txt = Join-Path $Folder 'BUILD.txt'
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { $r.Text = 'nothing installed'; return $r }
    $r.Text = 'the version from {0:yyyy-MM-dd HH:mm}' -f (Get-Item -LiteralPath $jar).LastWriteTime
    if (-not (Test-Path -LiteralPath $txt)) { return $r }
    $lines = @(Get-Content -LiteralPath $txt)
    $sha = ($lines | Where-Object { $_ -match '^sha256:' } | Select-Object -First 1) -replace '^sha256:\s*', ''
    if ($sha -ne (Get-Sha $jar)) { return $r }
    $commit = ($lines | Where-Object { $_ -match '^commit:' } | Select-Object -First 1) -replace '^commit:\s*', ''
    if ($commit) {
        $r.Text = $commit
        if ($commit -match '^([0-9a-f]{7,40})\b') { $r.Commit = $Matches[1] }
    }
    return $r
}

<#
    What is printing, from the farm's own desktop feed (GET /api/desktop, asked from inside the nginx container, so
    no port, certificate or login is involved). Needs bambu.desktop.token in data\.env. Without it the in-flight
    file still says which prints are running, only not for how much longer.
#>
function Get-Prints {
    $r = [pscustomobject]@{ TimesKnown = $false; Running = @(); Soon = @(); Why = '' }
    if ((Get-AppState) -ne 'running') { $r.TimesKnown = $true; $r.Why = 'the app is not running'; return $r }

    $token = $null
    $envFile = Join-Path $ProdPath 'data\.env'
    if (Test-Path -LiteralPath $envFile) {
        $hit = Get-Content -LiteralPath $envFile | Where-Object { $_ -match '^\s*bambu\.desktop\.token\s*=' } | Select-Object -Last 1
        if ($hit) { $token = ($hit -replace '^[^=]*=', '').Trim().Trim('"') }
    }
    if ($token) {
        $feed = @(Invoke-Native {
            docker compose exec -T nginx wget -q -O - -T 10 --header "Authorization: Bearer $token" http://bambuweb:8080/api/desktop
        })
        if ($feed -contains 'end') {
            $r.TimesKnown = $true
            foreach ($line in $feed) {
                if ($line -notmatch '^p\|') { continue }
                $f = $line.Split('|')
                $state = $f[3]; $percent = [int]$f[5]; $left = [int]$f[6]
                $busy = $state -eq 'PRINTING' -or $state -eq 'PAUSED' -or $left -gt 0 -or
                        ($f[4] -and $percent -gt 0 -and $percent -lt 100 -and ($state -eq 'HELD' -or $state -eq 'FAULT'))
                if (-not $busy) { continue }
                $p = [pscustomobject]@{ Printer = $f[1]; Job = $f[4]; Percent = $percent; Left = $left; State = $state }
                $r.Running += $p
                # Zero minutes is either the last moments or a print still heating up. Both are bad moments. A paused
                # print doesn't end by itself.
                if ($state -ne 'PAUSED' -and $left -le $SafeMinutes) { $r.Soon += $p }
            }
            return $r
        }
        $r.Why = 'the farm did not answer the status request'
    } else {
        $r.Why = 'bambu.desktop.token is not set in data\.env'
    }
    $inflight = Join-Path $ProdPath 'data\bambu-history-inflight.json'
    if (Test-Path -LiteralPath $inflight) {
        try {
            $j = Get-Content -LiteralPath $inflight -Raw | ConvertFrom-Json
            foreach ($prop in @($j.running.PSObject.Properties)) {
                if ($prop) { $r.Running += [pscustomobject]@{ Printer = $prop.Name; Job = $prop.Value.file; Percent = 0; Left = -1; State = 'PRINTING' } }
            }
        } catch { }
    }
    return $r
}

function Show-Print($p) {
    $when = if ($p.Left -lt 0) { 'time left unknown' }
            elseif ($p.State -eq 'PAUSED') { "paused at $($p.Percent)%" }
            elseif ($p.Left -eq 0 -and $p.Percent -lt 5) { 'just starting' }
            elseif ($p.Left -eq 0) { 'finishing now' }
            elseif ($p.Left -ge 60) { '{0}h {1}m left' -f [math]::Floor($p.Left / 60), ($p.Left % 60) }
            else { "$($p.Left) min left" }
    "$($p.Printer): $($p.Job) - $when"
}

# Returns when it is a good moment to restart the app, or when the person says to go ahead anyway.
function Wait-ForGoodMoment {
    Step 'Checking what is printing'
    $waiting = $false
    while ($true) {
        $s = Get-Prints
        if ($s.TimesKnown -and $s.Soon.Count -eq 0) {
            if ($s.Running.Count -eq 0) {
                Ok $(if ($s.Why) { "nothing to wait for: $($s.Why)" } else { 'nothing is printing' })
            } else {
                foreach ($p in $s.Running) { Info (Show-Print $p) }
                Ok 'no print is about to finish. The printers keep printing while the app restarts.'
            }
            return
        }
        if ($waiting) {
            if ($s.TimesKnown) {
                Info ('{0:HH:mm}  waiting for {1}' -f (Get-Date), (($s.Soon | ForEach-Object { Show-Print $_ }) -join '; '))
                Start-Sleep -Seconds 60
                continue
            }
            $waiting = $false
        }
        if ($s.TimesKnown) {
            Warn 'About to finish or just starting:'
            foreach ($p in $s.Soon) { Warn "  $(Show-Print $p)" }
            Warn 'A print that ends while the app restarts can be missing from History.'
            if ($Yes) { throw [StopQuietly]::new('A print is about to finish. Nothing was changed; run it again later.') }
            Info '[W] Wait and update when it is safe   [U] Update now anyway   [C] Cancel'
            switch (Read-Choice 'W, U or C' @('W', 'U', 'C')) {
                'W' { $waiting = $true; Info 'Waiting. Leave this window open. Closing it cancels the update.' }
                'U' { return }
                'C' { throw [StopQuietly]::new('Cancelled. Nothing was changed.') }
            }
        } else {
            Warn "Can't tell when the running prints end: $($s.Why)."
            foreach ($p in $s.Running) { Warn "  $(Show-Print $p)" }
            Warn 'Look at the farm page first: a print that ends while the app restarts can be missing from History.'
            if ($Yes) { throw [StopQuietly]::new('Could not check the running prints. Nothing was changed.') }
            Info '[U] Update now   [C] Cancel'
            if ((Read-Choice 'U or C' @('U', 'C')) -eq 'U') { return }
            throw [StopQuietly]::new('Cancelled. Nothing was changed.')
        }
    }
}

# Copies the version that is installed now, with its settings and data files, to update-backups\<time>. Call it with
# the app stopped, so the data files are complete.
function New-Backup {
    $root = Join-Path $ProdPath 'update-backups'
    $dir = Join-Path $root (Get-Date -Format 'yyyyMMdd-HHmmss')
    New-Item -ItemType Directory -Force -Path (Join-Path $dir 'config'), (Join-Path $dir 'data') | Out-Null

    $jar = Join-Path $ProdPath 'bambu-web.jar'
    if (Test-Path -LiteralPath $jar -PathType Leaf) {
        Copy-Item -LiteralPath $jar -Destination $dir
        if ((Get-Sha $jar) -ne (Get-Sha (Join-Path $dir 'bambu-web.jar'))) { throw 'The backup copy of the jar does not match.' }
    }
    $txt = Join-Path $ProdPath 'BUILD.txt'
    if (Test-Path -LiteralPath $txt) { Copy-Item -LiteralPath $txt -Destination $dir }

    Get-ChildItem -LiteralPath $ProdPath -Force |
        Where-Object { $_.Name -notin 'data', 'update-backups', 'BUILD.txt' -and $_.Name -notmatch '\.(jar|prev|log|zip)$' } |
        ForEach-Object {
            $size = if ($_.PSIsContainer) { (Get-ChildItem -LiteralPath $_.FullName -Recurse -File -Force | Measure-Object Length -Sum).Sum } else { $_.Length }
            if ($size -gt 20MB) { Warn "not in the backup, too big: $($_.Name)" }
            else { Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $dir 'config') -Recurse -Force }
        }
    # The data files the app rewrites. The library, the photos and the logs are big and an update doesn't touch them.
    $data = Join-Path $ProdPath 'data'
    if (Test-Path -LiteralPath $data) {
        Get-ChildItem -LiteralPath $data -File -Force |
            Where-Object { $_.Name -eq '.env' -or $_.Extension -eq '.json' } |
            Copy-Item -Destination (Join-Path $dir 'data') -Force
    }
    return $dir
}

# Whether this version of the app writes cleared-bed marks to disk. Before December 25, 2026 they were in memory only.
function Test-KeepsBedMarks([string]$Jar) {
    if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) { return $false }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($Jar)
    try { return $null -ne $zip.GetEntry('com/tfyre/bambu/printer/BedClearService$Mark.class') } finally { $zip.Dispose() }
}

function Get-Backups {
    $root = Join-Path $ProdPath 'update-backups'
    if (-not (Test-Path -LiteralPath $root)) { return }
    Get-ChildItem -LiteralPath $root -Directory |
        Where-Object { $_.Name -match '^\d{8}-\d{6}$' -and (Test-Path -LiteralPath (Join-Path $_.FullName 'bambu-web.jar')) } |
        Sort-Object Name -Descending
}

# Keeps the newest few, and always the one Undo would use: failed updates leave copies of the running version.
function Remove-OldBackups {
    $now = Get-Sha (Join-Path $ProdPath 'bambu-web.jar')
    $all = @(Get-Backups)
    $undo = $all | Where-Object { (Get-Sha (Join-Path $_.FullName 'bambu-web.jar')) -ne $now } | Select-Object -First 1
    foreach ($b in ($all | Select-Object -Skip $KeepBackups)) {
        if ($undo -and $b.Name -eq $undo.Name) { continue }
        Remove-Item -LiteralPath $b.FullName -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# Puts a backup's jar and BUILD.txt into the farm folder. The app must be stopped.
function Restore-Version([string]$From) {
    Copy-Item -LiteralPath (Join-Path $From 'bambu-web.jar') -Destination (Join-Path $ProdPath 'bambu-web.jar') -Force
    $txt = Join-Path $ProdPath 'BUILD.txt'
    if (Test-Path -LiteralPath (Join-Path $From 'BUILD.txt')) {
        Copy-Item -LiteralPath (Join-Path $From 'BUILD.txt') -Destination $txt -Force
    } elseif (Test-Path -LiteralPath $txt) {
        Remove-Item -LiteralPath $txt
    }
}

function Invoke-Setup {
    Step 'Setting up the one-click update'
    if (-not $ProdPath) {
        # The farm's folder on the machine it runs on, when nothing says otherwise.
        $usual = 'C:\Bambu-Farm-Data\bambu-liveview'
        $hint = Join-Path $PSScriptRoot 'prod-path.txt'
        if (-not $env:BAMBUFARM_PROD -and -not (Test-Path -LiteralPath $hint) -and (Test-Path -LiteralPath (Join-Path $usual 'compose.yml'))) {
            $script:ProdPath = $usual
        }
    }
    $script:ProdPath = Resolve-ProdPath -Explicit $ProdPath
    Set-Content -LiteralPath (Join-Path $PSScriptRoot 'prod-path.txt') -Value $ProdPath -Encoding ASCII

    $desktop = [Environment]::GetFolderPath('Desktop')
    $shell = New-Object -ComObject WScript.Shell
    $icon = Join-Path $PSScriptRoot 'installer\launcher\icon.ico'
    foreach ($s in @(
            @{ Name = 'Update BambuFarm'; Args = ''; Tip = 'Build the newest version from the project folder and install it on the live farm' },
            @{ Name = 'Undo BambuFarm update'; Args = ' -Undo'; Tip = 'Go back to the version that ran before the last update' })) {
        $l = $shell.CreateShortcut((Join-Path $desktop "$($s.Name).lnk"))
        $l.TargetPath = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
        $l.Arguments = '-NoProfile -ExecutionPolicy Bypass -File "{0}"{1}' -f (Join-Path $PSScriptRoot 'update-live.ps1'), $s.Args
        $l.WorkingDirectory = $PSScriptRoot
        $l.Description = $s.Tip
        if (Test-Path -LiteralPath $icon) { $l.IconLocation = $icon }
        $l.Save()
        Ok "on the desktop: $($s.Name)"
    }
}

function Test-Ready {
    Step 'Checking the farm'
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { throw 'Docker is not installed on this computer, so this is not the one the farm runs on.' }
    Invoke-Native { docker info } | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Docker is not running. Start Docker Desktop, wait until it says it is running, then try again.' }
    $services = @(Invoke-Native { docker compose config --services })
    if ($services -notcontains 'bambuweb') { throw "compose.yml in $ProdPath has no bambuweb service, or it can't be read." }
    $free = (Get-Item -LiteralPath $ProdPath).PSDrive.Free
    if ($free -and $free -lt 3GB) { throw ('Only {0:N1} GB free on the disk. The build and the backup need 3 GB.' -f ($free / 1GB)) }
    Ok "Docker is running, the app is $(Get-AppState)"
}

function Invoke-Update {
    Test-Ready
    $installed = Get-Installed $ProdPath
    $build = $canBuild -and -not $SkipBuild

    Step 'What would change'
    Info "installed now: $($installed.Text)"
    if ($build -and (Get-Command git -ErrorAction SilentlyContinue)) {
        $head = @(Invoke-Native { git -C $PSScriptRoot log -1 '--format=%h %s' })[0]
        if ($head) {
            Info "new version:   $head"
            if ($installed.Commit) {
                $log = @(Invoke-Native { git -C $PSScriptRoot log --no-merges '--format=%s' "$($installed.Commit)..HEAD" })
                if ($LASTEXITCODE -eq 0) {
                    if ($log.Count -eq 0) { Info 'No new commits since the installed version.' }
                    foreach ($l in ($log | Select-Object -First 15)) { Info "  + $l" }
                    if ($log.Count -gt 15) { Info "  and $($log.Count - 15) more" }
                }
            }
            $dirty = @(Invoke-Native { git -C $PSScriptRoot status --porcelain --untracked-files=no })
            if ($dirty.Count) {
                Warn "$($dirty.Count) file(s) have changes that aren't committed. They go into this build too:"
                foreach ($d in ($dirty | Select-Object -First 8)) { Warn "  $d" }
            }
        }
    } elseif (-not $build) {
        if (-not (Test-Path -LiteralPath $jarNew)) { throw "No jar to install at $jarNew." }
        if (Test-Path -LiteralPath $buildInfo) {
            Info ('new version:   ' + ((Get-Content -LiteralPath $buildInfo | Where-Object { $_ -match '^commit:' } | Select-Object -First 1) -replace '^commit:\s*', ''))
        }
    }
    if (-not (Test-KeepsBedMarks (Join-Path $ProdPath 'bambu-web.jar'))) {
        Info 'The restart forgets which beds you marked as cleared. Mark them again afterwards, if they still are.'
    }
    if (-not $Yes -and (Read-Choice 'Update the live farm? Y or N' @('Y', 'N')) -eq 'N') { throw [StopQuietly]::new('Cancelled. Nothing was changed.') }

    if ($build) {
        Step 'Building the new version (the farm keeps running)'
        try { & (Join-Path $PSScriptRoot 'build.ps1') -Force }
        catch { throw "The build failed, so nothing was changed on the farm. $($_.Exception.Message)" }
        finally { Set-Location -LiteralPath $ProdPath }   # build.ps1 and deploy.ps1 move to the project folder
    }
    # BUILD.txt goes to the farm folder only if it describes this jar.
    $sha = Get-Sha $jarNew
    $infoMatches = (Test-Path -LiteralPath $buildInfo) -and ((Get-Content -LiteralPath $buildInfo -Raw) -match [regex]::Escape($sha))

    Wait-ForGoodMoment

    Step 'Backing up'
    $hadJar = Test-Path -LiteralPath (Join-Path $ProdPath 'bambu-web.jar') -PathType Leaf
    try {
        Stop-App
        $backup = New-Backup
    } catch {
        $why = $_.Exception.Message
        Warn 'The backup failed. Starting the farm again, unchanged.'
        $up = Start-App
        throw "The backup failed, so nothing was updated. $why$(if (-not $up) { ' THE FARM DID NOT START AGAIN: look at Docker Desktop.' })"
    }
    Ok "saved to $backup"

    try {
        & (Join-Path $PSScriptRoot 'deploy.ps1') -SkipBuild -ProdPath $ProdPath
        Set-Location -LiteralPath $ProdPath
        # deploy.ps1 reads the log, where the previous start can still be in view if it was seconds ago.
        Info 'Making sure it stays up...'
        if (-not (Wait-App)) { throw 'The new version started but does not keep answering.' }
    } catch {
        $why = $_.Exception.Message
        Set-Location -LiteralPath $ProdPath
        if (-not $hadJar) { throw }
        Step 'The new version did not start. Putting the old one back'
        Stop-App
        $phantom = Join-Path $ProdPath 'bambu-web.jar'
        if (Test-Path -LiteralPath $phantom -PathType Container) { Remove-Item -LiteralPath $phantom -Recurse -Force }
        Restore-Version $backup
        if (Start-App) { throw "The update failed, and the farm is back on the version it had before. $why" }
        throw "The update failed, and the old version did not start either. The farm is DOWN. The old version, settings and data are in $backup. $why"
    }
    if ($infoMatches) { Copy-Item -LiteralPath $buildInfo -Destination (Join-Path $ProdPath 'BUILD.txt') -Force }
    Remove-OldBackups
    Step 'Updated'
    Ok "The farm now runs: $((Get-Installed $ProdPath).Text)"
    Info 'If something looks wrong, use "Undo BambuFarm update".'
}

function Invoke-Undo {
    Test-Ready
    $jar = Join-Path $ProdPath 'bambu-web.jar'
    $now = if (Test-Path -LiteralPath $jar -PathType Leaf) { Get-Sha $jar } else { '' }
    $target = Get-Backups | Where-Object { (Get-Sha (Join-Path $_.FullName 'bambu-web.jar')) -ne $now } | Select-Object -First 1
    if (-not $target) { throw [StopQuietly]::new('There is no earlier version to go back to.') }

    Step 'Going back'
    Info "installed now: $((Get-Installed $ProdPath).Text)"
    Info "going back to: $((Get-Installed $target.FullName).Text) (saved $($target.Name))"
    Info 'Orders, history and settings stay as they are now.'
    $keeps = (Test-KeepsBedMarks $jar) -and (Test-KeepsBedMarks (Join-Path $target.FullName 'bambu-web.jar'))
    if (-not $keeps) {
        Info 'The restart forgets which beds you marked as cleared. Mark them again afterwards, if they still are.'
    }
    if (-not $Yes -and (Read-Choice 'Go back? Y or N' @('Y', 'N')) -eq 'N') { throw [StopQuietly]::new('Cancelled. Nothing was changed.') }
    Wait-ForGoodMoment

    Step 'Switching'
    try {
        Stop-App
        $backup = New-Backup
        Restore-Version $target.FullName
    } catch {
        $why = $_.Exception.Message
        $up = Start-App
        throw "Going back failed. $why$(if (-not $up) { ' THE FARM DID NOT START AGAIN: look at Docker Desktop.' })"
    }
    if (-not (Start-App)) {
        Warn 'That version did not start. Returning to the one you had.'
        Stop-App
        if (Test-Path -LiteralPath (Join-Path $backup 'bambu-web.jar')) { Restore-Version $backup }
        if (Start-App) { throw 'The earlier version did not start, so the farm is back on the one you had.' }
        throw "Neither version started. The farm is DOWN. Your files are in $backup."
    }
    Remove-OldBackups
    Step 'Done'
    Ok "The farm now runs: $((Get-Installed $ProdPath).Text)"
}

# --- run ------------------------------------------------------------------------------------------
$exit = 0
$mutex = $null
$transcript = $false
$here = Get-Location
try {
    if ($Setup) {
        Invoke-Setup
    } else {
        $ProdPath = Resolve-ProdPath -Explicit $ProdPath
        $mutex = New-Object System.Threading.Mutex($false, 'BambuFarmLiveUpdate')
        $mine = $false
        try { $mine = $mutex.WaitOne(0) } catch [System.Threading.AbandonedMutexException] { $mine = $true }
        if (-not $mine) { $mutex.Dispose(); $mutex = $null; throw [StopQuietly]::new('Another update is already running in a different window.') }
        try { Start-Transcript -LiteralPath (Join-Path $ProdPath 'update-live.log') -Force | Out-Null; $transcript = $true } catch { }
        Set-Location -LiteralPath $ProdPath
        if ($Undo) { Invoke-Undo } else { Invoke-Update }
    }
} catch {
    $exit = 1
    if ($_.Exception -is [StopQuietly]) { Write-Host "`n   $($_.Exception.Message)" -ForegroundColor Yellow }
    else {
        Write-Host "`n   $($_.Exception.Message)" -ForegroundColor Red
        if ($transcript) { Write-Host "   The full log is $(Join-Path $ProdPath 'update-live.log')" -ForegroundColor DarkGray }
    }
} finally {
    Set-Location $here
    if ($transcript) { try { Stop-Transcript | Out-Null } catch { } }
    if ($mutex) { $mutex.ReleaseMutex(); $mutex.Dispose() }
}
if (-not $Yes) { Read-Host "`nPress Enter to close" | Out-Null }
exit $exit
