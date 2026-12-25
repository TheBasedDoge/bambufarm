<#
.SYNOPSIS
    Sets up the Docker version of the farm on a computer that doesn't have it yet.

.DESCRIPTION
    Asks whether to start a new farm or to move an existing one, then does the rest: the folder, the certificate,
    the containers, and the desktop shortcuts for updates. Needs Docker Desktop. It never writes into a farm that
    is already there; use update-live.ps1 for that.

    New farm:  asks for a web password. Printers are added afterwards in the app, under Settings.
    Move:      copies an existing farm folder (from the old computer, a share or a USB disk) with its data, orders,
               settings and certificates. The old farm has to be off, and stay off: two farms on the same printers
               both start prints.

.PARAMETER Target
    Where the farm goes. Default C:\Bambu-Farm-Data\bambu-liveview.

.PARAMETER From
    The farm folder to move. Asked for when left out.

.PARAMETER Cameras
    For an installed farm: connect the cameras of the X1 and H2 printers in data\.env to the camera relay. Run it
    after adding such a printer, or when its camera stops working after a firmware update. It rewrites printers.list
    and printers.env, and keeps the old ones as .bak files.

.PARAMETER Certificate
    For an installed farm: let the app's Certificate page replace the HTTPS certificate. Once is enough. It adds
    nginx-certificate.sh and compose.override.yml to the farm folder and starts the web server again; the app and the
    camera relay keep running. If the page doesn't come back with the same certificate, it undoes that.

.PARAMETER MakeKit
    Build the app and pack a zip with everything a new computer needs, in dist\. It contains no settings, no data
    and no secrets. On the new computer: unzip it and double-click "Install BambuFarm server".

.PARAMETER SkipBuild
    With -MakeKit, or in a project folder: use the jar already in bambu\target.
#>
[CmdletBinding()]
param(
    [string]$Target,
    [string]$From,
    [switch]$Cameras,
    [switch]$Certificate,
    [switch]$MakeKit,
    [switch]$SkipBuild
)

. "$PSScriptRoot\bambufarm-common.ps1"
. "$PSScriptRoot\live-common.ps1"

$ErrorActionPreference = 'Stop'
if (Test-Path variable:PSNativeCommandUseErrorActionPreference) {
    $PSNativeCommandUseErrorActionPreference = $false
}

$defaultTarget = 'C:\Bambu-Farm-Data\bambu-liveview'
$templates = Join-Path $PSScriptRoot 'docker\bambu-liveview'
$jarNew    = Join-Path $PSScriptRoot 'bambu\target\bambu-web.jar'
$buildInfo = Join-Path $PSScriptRoot 'dist\BUILD.txt'
$canBuild  = Test-Path -LiteralPath (Join-Path $PSScriptRoot 'pom.xml')

# Without a BOM and with LF: these files are read inside Linux containers.
function Write-Text([string]$Path, [string]$Text) {
    [IO.File]::WriteAllText($Path, $Text.Replace("`r`n", "`n"), (New-Object Text.UTF8Encoding $false))
}

function Test-Docker {
    Step 'Checking Docker'
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Warn 'This computer has no Docker yet. The farm runs in it.'
        Info 'Install Docker Desktop from https://www.docker.com/products/docker-desktop/, restart the computer if it'
        Info 'asks, start Docker Desktop once, and then run this again.'
        throw [StopQuietly]::new('Waiting for Docker Desktop. Nothing was installed.')
    }
    Invoke-Native { docker info } | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Docker is not running. Start Docker Desktop, wait until it says it is running, then run this again.' }
    Ok 'Docker is running'
}

# This computer's address on the network, or $null. Connecting a UDP socket sends nothing.
function Get-LanIp {
    $udp = New-Object Net.Sockets.UdpClient
    try { $udp.Connect('192.0.2.1', 9); return $udp.Client.LocalEndPoint.Address.ToString() } catch { return $null } finally { $udp.Close() }
}

# The name Linux uses for this computer's time zone. The app counts days with it.
function Get-FarmTimezone {
    $map = @{
        'Eastern Standard Time' = 'America/New_York'; 'Central Standard Time' = 'America/Chicago'
        'Mountain Standard Time' = 'America/Denver'; 'US Mountain Standard Time' = 'America/Phoenix'
        'Pacific Standard Time' = 'America/Los_Angeles'; 'Alaskan Standard Time' = 'America/Anchorage'
        'Hawaiian Standard Time' = 'Pacific/Honolulu'; 'Atlantic Standard Time' = 'America/Halifax'
        'GMT Standard Time' = 'Europe/London'; 'W. Europe Standard Time' = 'Europe/Berlin'
        'Romance Standard Time' = 'Europe/Paris'; 'Central Europe Standard Time' = 'Europe/Budapest'
        'Central European Standard Time' = 'Europe/Warsaw'; 'FLE Standard Time' = 'Europe/Helsinki'
        'India Standard Time' = 'Asia/Kolkata'; 'China Standard Time' = 'Asia/Shanghai'
        'Singapore Standard Time' = 'Asia/Singapore'; 'Tokyo Standard Time' = 'Asia/Tokyo'
        'AUS Eastern Standard Time' = 'Australia/Sydney'; 'New Zealand Standard Time' = 'Pacific/Auckland'
    }
    $id = [TimeZoneInfo]::Local.Id
    if ($map.ContainsKey($id)) { return $map[$id] }
    if ($id -match '^[A-Za-z]+/[A-Za-z_/]+$') { return $id }
    while ($true) {
        $a = "$(Read-Host '   Your time zone, like America/New_York or Europe/Berlin')".Trim()
        if ($a -match '^[A-Za-z]+/[A-Za-z_/]+$') { return $a }
    }
}

function Read-Password {
    while ($true) {
        $a = "$(Read-Host '   Choose a password for the farm page (8 characters or more)')"
        if ($a.Length -lt 8) { Warn 'That is shorter than 8 characters.'; continue }
        if ($a -notmatch '^[\x21-\x7e]+$') { Warn 'Use letters, digits and signs from an English keyboard, and no spaces.'; continue }
        return $a
    }
}

# How a value has to be written in .env for the app to read back the same text.
function ConvertTo-EnvValue([string]$v) {
    $v = $v.Replace('\', '\\')
    if ($v.Contains('${') -or $v.Contains('$$')) { $v = $v.Replace('$', '$$') }
    return $v
}

function New-Token {
    $b = New-Object byte[] 24
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($b) } finally { $rng.Dispose() }
    return ($b | ForEach-Object { $_.ToString('x2') }) -join ''
}

# The first run of the app image also builds it.
function Build-Image {
    Step 'Downloading and preparing the containers (a few minutes the first time)'
    & { $ErrorActionPreference = 'Continue'; docker compose build bambuweb 2>&1 } | ForEach-Object { "$_" } | Set-Variable out
    if ($LASTEXITCODE -ne 0) { $out | Select-Object -Last 15 | ForEach-Object { Info $_ }; throw 'Docker could not prepare the app container.' }
    & { $ErrorActionPreference = 'Continue'; docker compose pull mediamtx nginx 2>&1 } | ForEach-Object { "$_" } | Set-Variable out
    if ($LASTEXITCODE -ne 0) { $out | Select-Object -Last 15 | ForEach-Object { Info $_ }; throw 'Docker could not download the camera relay or the web server.' }
    Ok 'ready'
}

function Start-Farm {
    Step 'Starting the farm'
    & { $ErrorActionPreference = 'Continue'; docker compose up -d 2>&1 } | ForEach-Object { "$_" } | Set-Variable out
    if ($LASTEXITCODE -ne 0) {
        $out | Select-Object -Last 8 | ForEach-Object { Info $_ }
        throw 'Docker could not start the farm. If it says a port is in use, another program or another farm has it.'
    }
    if (-not (Wait-App)) {
        Invoke-Native { docker compose logs --no-color --no-log-prefix --tail 25 bambuweb } | ForEach-Object { Info $_ }
        throw 'The app started but does not answer.'
    }
    Ok 'the farm answers'
    # The farm works without the relay, only the X1 and H2 cameras don't, so this is no reason to stop.
    $relay = @(Invoke-Native { docker compose ps --all --format '{{.State}}' mediamtx })[0]
    if ($relay -ne 'running') { Warn "The camera relay is $relay, not running. See: docker compose logs mediamtx" }
}

function New-Farm {
    if (-not $canBuild -or $SkipBuild) {
        if (-not (Test-Path -LiteralPath $jarNew)) { throw "The app itself is missing: $jarNew." }
    }
    Step 'A new farm'
    $password = Read-Password
    $zone = Get-FarmTimezone
    $ip = Get-LanIp
    if ($canBuild -and -not $SkipBuild) {
        & (Join-Path $PSScriptRoot 'build.ps1') -Force
    }

    Step 'Creating the folder'
    New-Item -ItemType Directory -Force -Path (Join-Path $Target 'data\https') | Out-Null
    Copy-Item -LiteralPath $jarNew -Destination (Join-Path $Target 'bambu-web.jar')
    if (Test-Path -LiteralPath $buildInfo) { Copy-Item -LiteralPath $buildInfo -Destination $Target }
    Copy-Item -LiteralPath (Join-Path $templates 'server - Dockerfile') -Destination (Join-Path $Target 'Dockerfile')
    # The app may ask the relay to reconnect a frozen camera. The relay keeps only a hash of that password.
    $relayPass = New-Token
    $sha = [Security.Cryptography.SHA256]::Create()
    try { $hash = [Convert]::ToBase64String($sha.ComputeHash([Text.Encoding]::ASCII.GetBytes($relayPass))) } finally { $sha.Dispose() }
    $text = [IO.File]::ReadAllText((Join-Path $templates 'example - mediamtx.yml'))
    Write-Text (Join-Path $Target 'mediamtx.yml') $text.Replace('REPLACE-WITH-BASE64-SHA256-OF-THE-PASSWORD', $hash)
    $text = [IO.File]::ReadAllText((Join-Path $templates 'server - compose.yml'))
    Write-Text (Join-Path $Target 'compose.yml') $text.Replace('FARM_TIMEZONE', $zone)
    $text = [IO.File]::ReadAllText((Join-Path $templates 'reverse-proxy.conf'))
    Write-Text (Join-Path $Target 'reverse-proxy.conf') $text.Replace('YOUR_HOSTNAME', '_')
    Write-Text (Join-Path $Target 'nginx-certificate.sh') ([IO.File]::ReadAllText((Join-Path $templates 'nginx-certificate.sh')))
    $text = [IO.File]::ReadAllText((Join-Path $templates 'example - mediamtx.env'))
    Write-Text (Join-Path $Target 'mediamtx.env') $text.Replace('FIXME_this_is_my_docker_host_ip', $(if ($ip) { $ip } else { '127.0.0.1' }))
    Write-Text (Join-Path $Target 'printers.env') "# Written by install-live.ps1 -Cameras. Empty until an X1 or H2 printer is added.`n"
    Write-Text (Join-Path $Target 'data\.env') @"
# BambuFarm settings. The app's Settings pages change this file.
quarkus.http.host=0.0.0.0
quarkus.http.port=8080
quarkus.http.limits.max-body-size=300M
quarkus.log.file.enable=true
quarkus.log.file.path=application.log
bambu.dark-mode=true
bambu.use-bouncy-castle=true
bambu.live-view-url=/_camerastream/
bambu.mediamtx-rtsp-url=rtsp://mediamtx:8554
bambu.mediamtx-api-url=http://mediamtx:9997
bambu.mediamtx-api-user=farmapi
bambu.mediamtx-api-pass=$relayPass
bambu.users.admin.password=$(ConvertTo-EnvValue $password)
bambu.users.admin.role=admin
# Read-only. Lets the updater see which prints are about to finish.
bambu.desktop.token=$(New-Token)

"@
    Ok $Target
    Set-Location -LiteralPath $Target
    Build-Image

    # Made in the app container, which has openssl. Self-signed: browsers warn once per device.
    $names = 'subjectAltName=DNS:localhost,DNS:' + [Net.Dns]::GetHostName() + ',IP:127.0.0.1' + $(if ($ip) { ",IP:$ip" })
    Invoke-Native {
        docker compose run --rm --no-deps -T --entrypoint openssl bambuweb req -x509 -newkey rsa:2048 -nodes -days 3650 -subj /CN=BambuFarm -addext $names -keyout /data/key.pem -out /data/cert.pem
    } | Out-Null
    foreach ($f in 'cert.pem', 'key.pem') {
        $made = Join-Path $Target "data\$f"
        if (-not (Test-Path -LiteralPath $made)) { throw 'Could not make the certificate.' }
        Move-Item -LiteralPath $made -Destination (Join-Path $Target $f)
    }
    Start-Farm
    $script:lanIp = $ip
}

function Move-Farm {
    $source = $From.Trim().Trim('"').TrimEnd('\')
    foreach ($f in 'compose.yml', 'bambu-web.jar', 'data\.env') {
        if (-not (Test-Path -LiteralPath (Join-Path $source $f) -PathType Leaf)) { throw "$source is not a farm folder: it has no $f." }
    }
    Step 'Moving the farm'
    Warn 'The old farm must be off before this starts, and stay off. Two farms on the same printers both take orders'
    Warn 'and both start prints, so parts get printed twice. On the old computer, in its farm folder:'
    Warn '    docker compose down'
    if ((Read-Choice 'Is the old farm off? Y or N' @('Y', 'N')) -eq 'N') { throw [StopQuietly]::new('Turn the old farm off first, then run this again. Nothing was installed.') }

    Info "Copying $source. This can take a while."
    New-Item -ItemType Directory -Force -Path $Target | Out-Null
    # compose.yml goes last: with it in place the folder counts as an installed farm.
    Get-ChildItem -LiteralPath $source -Force |
        Where-Object { $_.Name -notin 'compose.yml', 'update-backups', 'heartbeat-state.json' } |
        ForEach-Object { Copy-Item -LiteralPath $_.FullName -Destination $Target -Recurse -Force }
    if ((Get-FileHash -LiteralPath (Join-Path $source 'bambu-web.jar')).Hash -ne (Get-FileHash -LiteralPath (Join-Path $Target 'bambu-web.jar')).Hash) { throw 'The copy of the app does not match the original.' }
    $count = { param($p) (Get-ChildItem -LiteralPath (Join-Path $p 'data') -Recurse -File -Force | Measure-Object).Count }
    $a = & $count $source; $b = & $count $Target
    if ($a -ne $b) { throw "The copy is incomplete: $b of $a data files. Is the old farm still running?" }
    Copy-Item -LiteralPath (Join-Path $source 'compose.yml') -Destination $Target
    Ok "$b data files copied"

    # Live video goes straight to this computer's address, so the relay has to announce it.
    $ip = Get-LanIp
    $envFile = Join-Path $Target 'mediamtx.env'
    if ($ip -and (Test-Path -LiteralPath $envFile)) {
        $text = [IO.File]::ReadAllText($envFile)
        if ($text -match '(?m)^MTX_WEBRTCADDITIONALHOSTS=(.*)$' -and ($Matches[1].Trim() -split ',') -notcontains $ip) {
            Write-Text $envFile ($text -replace '(?m)^(MTX_WEBRTCADDITIONALHOSTS=)(.*?)\s*$', ('${1}' + $ip + ',${2}'))
            Info "added this computer's address, $ip, to mediamtx.env"
        }
    }
    Set-Location -LiteralPath $Target
    Build-Image
    Start-Farm
    $script:lanIp = $ip
}

# Printers in data\.env whose camera goes through the relay: X1 and H2 models, or live-view switched on.
function Get-RelayPrinters([string]$EnvFile) {
    $all = @{}
    foreach ($line in [IO.File]::ReadAllLines($EnvFile)) {
        if ($line -match '^\s*bambu\.printers\.([^.=\s]+)\.([a-z.-]+)\s*=\s*(.*?)\s*$') {
            $id = $Matches[1]; $key = $Matches[2]; $value = $Matches[3]
            if (-not $all.ContainsKey($id)) { $all[$id] = @{} }
            $all[$id][$key] = $value
        }
    }
    foreach ($id in ($all.Keys | Sort-Object)) {
        $p = $all[$id]
        if ($p['enabled'] -eq 'false' -or $p['stream.live-view'] -ne 'true') { continue }
        [pscustomobject]@{ Id = $id; Ip = $p['ip']; Code = $p['access-code'] }
    }
}

# SHA-256 of the certificate a server shows, or $null. For a printer's camera: they sign their own, so the relay needs it.
function Get-Fingerprint([string]$Ip, [int]$Port) {
    $tcp = New-Object Net.Sockets.TcpClient
    try {
        if (-not $tcp.ConnectAsync($Ip, $Port).Wait(5000)) { return $null }
        $ssl = New-Object Net.Security.SslStream($tcp.GetStream(), $false, ([Net.Security.RemoteCertificateValidationCallback] { $true }))
        try {
            $ssl.AuthenticateAsClient($Ip, $null, [Security.Authentication.SslProtocols]::Tls12, $false)
            $sha = [Security.Cryptography.SHA256]::Create()
            try { return (($sha.ComputeHash($ssl.RemoteCertificate.GetRawCertData()) | ForEach-Object { $_.ToString('x2') }) -join '') }
            finally { $sha.Dispose() }
        } finally { $ssl.Dispose() }
    } catch { return $null } finally { $tcp.Close() }
}

function Connect-Cameras {
    Step 'Connecting the X1 and H2 cameras'
    $printers = @(Get-RelayPrinters (Join-Path $Target 'data\.env'))
    if ($printers.Count -eq 0) {
        Info 'No printer in the settings has its camera on the relay. P1 and A1 printers do not need this.'
        return
    }
    $relay = "# Written by install-live.ps1 -Cameras from data\.env. Run that again instead of editing this.`n"
    $list = "# <name> <ip> <access-code>`n"
    $done = 0
    foreach ($p in $printers) {
        if ($p.Id -notmatch '^[A-Za-z0-9-]+$') { Warn "$($p.Id): the relay can't use an id with this character in it"; continue }
        $fp = Get-Fingerprint $p.Ip 322
        if (-not $fp) { Warn "$($p.Id): no answer from its camera at $($p.Ip). Is it on, with LAN Mode Liveview switched on?"; continue }
        $relay += "MTX_PATHS_$($p.Id.ToUpper())_SOURCE=rtsps://bblp:$($p.Code)@$($p.Ip):322/streaming/live/1`nMTX_PATHS_$($p.Id.ToUpper())_SOURCEFINGERPRINT=$fp`n`n"
        $list += "$($p.Id) $($p.Ip) $($p.Code)`n"
        $done++
        Ok "$($p.Id): found"
    }
    if ($done -lt $printers.Count) { Warn 'Nothing was changed, because that would drop the cameras that did not answer.'; return }
    foreach ($f in 'printers.env', 'printers.list') {
        $old = Join-Path $Target $f
        if (Test-Path -LiteralPath $old) { Copy-Item -LiteralPath $old -Destination "$old.$(Get-Date -Format 'yyyyMMdd-HHmmss').bak" }
    }
    Write-Text (Join-Path $Target 'printers.env') $relay
    Write-Text (Join-Path $Target 'printers.list') $list
    & { $ErrorActionPreference = 'Continue'; docker compose up -d mediamtx 2>&1 } | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'The camera relay did not start again.' }
    Ok 'the camera relay has them now'
}

function Start-WebServer {
    # Without the services it depends on, so the app and the camera relay aren't touched
    & { $ErrorActionPreference = 'Continue'; docker compose --progress quiet up -d --no-deps nginx 2>&1 } | ForEach-Object { "$_" } | Set-Variable out
    if ($LASTEXITCODE -ne 0) { Warn "Docker could not start the web server: $($out | Select-Object -Last 1)"; return $false }
    return $true
}

# The port of this computer that leads to the farm's page.
function Get-WebPort {
    $line = @(Invoke-Native { docker compose port nginx 443 })[0]
    if ($line -match ':(\d+)$') { return [int]$Matches[1] }
    throw 'The web server is not running, or it is not the one that has the HTTPS certificate. Nothing was changed.'
}

# Waits for the page to show this certificate.
function Wait-Certificate([string]$Fingerprint) {
    $deadline = (Get-Date).AddSeconds(40)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 2
        try { if ((Get-Fingerprint '127.0.0.1' (Get-WebPort)) -eq $Fingerprint) { return $true } } catch { }
    }
    return $false
}

function Connect-Certificate {
    Step 'Letting the app replace the HTTPS certificate'
    $script = Join-Path $Target 'nginx-certificate.sh'
    $override = Join-Path $Target 'compose.override.yml'
    $services = Invoke-Native { docker compose config }
    if ($LASTEXITCODE -ne 0) { throw "Docker can't read compose.yml in $Target. Nothing was changed." }
    if (($services -join "`n") -match 'nginx-certificate\.sh') { Ok 'This was set up already.'; return }
    foreach ($f in 'compose.override.yml', 'compose.override.yaml', 'docker-compose.override.yml', 'docker-compose.override.yaml') {
        if (Test-Path -LiteralPath (Join-Path $Target $f)) { throw "There is already a $f in $Target. Add the lines from docker\bambu-liveview\server - compose.yml to it by hand. Nothing was changed." }
    }
    $before = Get-Fingerprint '127.0.0.1' (Get-WebPort)
    if (-not $before) { throw 'The farm page does not answer over HTTPS. Nothing was changed.' }

    $folder = Join-Path $Target 'data\https'
    $hadFolder = Test-Path -LiteralPath $folder
    New-Item -ItemType Directory -Force -Path $folder | Out-Null
    Write-Text $script ([IO.File]::ReadAllText((Join-Path $templates 'nginx-certificate.sh')))
    Write-Text $override @"
# Written by install-live.ps1 -Certificate: lets the app's Certificate page replace the HTTPS certificate.
# To undo it, delete this file and run: docker compose up -d --no-deps nginx
services:
    nginx:
        volumes:
            - ./data/https:/farm-https:ro
            - ./nginx-certificate.sh:/nginx-certificate.sh:ro
        command: /bin/sh /nginx-certificate.sh
"@
    if ((Start-WebServer) -and (Wait-Certificate $before)) {
        Ok 'Done. The farm page is back with the certificate it had.'
        Info 'You can replace it in the app, under Settings > Certificate.'
        return
    }
    Warn 'The farm page did not come back as it was. Undoing this.'
    Invoke-Native { docker compose logs --no-color --no-log-prefix --tail 10 nginx } | ForEach-Object { Info $_ }
    Remove-Item -LiteralPath $override, $script
    if (-not $hadFolder) { Remove-Item -LiteralPath $folder }   # the app takes the folder as a sign that this is set up
    if ((Start-WebServer) -and (Wait-Certificate $before)) { throw 'It did not work, and the farm page is back the way it was.' }
    throw "It did not work, and the farm page does not answer. In $Target, run: docker compose up -d nginx"
}

function New-Kit {
    if (-not $SkipBuild) { & (Join-Path $PSScriptRoot 'build.ps1') -Force }
    if (-not (Test-Path -LiteralPath $jarNew)) { throw "No jar at $jarNew." }
    Step 'Packing the kit'
    $name = 'BambuFarm-Server-{0:yyyy.MM.dd}' -f (Get-Date)
    $work = Join-Path ([IO.Path]::GetTempPath()) ("$name-" + [Guid]::NewGuid().ToString('N'))
    $kit = Join-Path $work $name
    # Named one by one, so nothing else in the project folder can slip in.
    $files = @('install-live.ps1', 'update-live.ps1', 'live-common.ps1', 'deploy.ps1', 'bambufarm-common.ps1',
        'Install BambuFarm server.cmd', 'Set up one-click update.cmd', 'LICENSE.txt', 'THIRD-PARTY-NOTICES.md', 'bambu\target\bambu-web.jar',
        'docker\bambu-liveview\server - compose.yml', 'docker\bambu-liveview\server - Dockerfile',
        'docker\bambu-liveview\example - mediamtx.yml', 'docker\bambu-liveview\example - mediamtx.env',
        'docker\bambu-liveview\reverse-proxy.conf', 'docker\bambu-liveview\nginx-certificate.sh', 'Set up certificate page.cmd')
    if ((Test-Path -LiteralPath $buildInfo) -and ((Get-Content -LiteralPath $buildInfo -Raw) -match (Get-FileHash -LiteralPath $jarNew).Hash)) { $files += 'dist\BUILD.txt' }
    foreach ($f in $files) {
        $to = Join-Path $kit $f
        New-Item -ItemType Directory -Force -Path (Split-Path $to -Parent) | Out-Null
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot $f) -Destination $to
    }
    $dist = Join-Path $PSScriptRoot 'dist'
    New-Item -ItemType Directory -Force -Path $dist | Out-Null
    $zip = Join-Path $dist "$name.zip"
    Compress-Archive -Path $kit -DestinationPath $zip -Force
    Ok $zip
    Info 'On the new computer: unzip it, then double-click "Install BambuFarm server".'
    Info 'On a computer that has the farm already, "Set up one-click update" and then "Update BambuFarm" installs this version.'
}

# --- run ------------------------------------------------------------------------------------------
$exit = 0
$here = Get-Location
try {
    if ($MakeKit) {
        New-Kit
    } elseif ($Cameras) {
        $Target = Resolve-ProdPath -Explicit $Target
        Test-Docker
        Set-Location -LiteralPath $Target
        Connect-Cameras
    } elseif ($Certificate) {
        $Target = Resolve-ProdPath -Explicit $Target
        Test-Docker
        Set-Location -LiteralPath $Target
        Connect-Certificate
    } else {
        Test-Docker
        if (-not $Target) {
            $Target = "$(Read-Host "   Where should the farm go? Press Enter for $defaultTarget")".Trim().Trim('"')
            if (-not $Target) { $Target = $defaultTarget }
        }
        $Target = $Target.TrimEnd('\')
        if (Test-Path -LiteralPath (Join-Path $Target 'compose.yml')) {
            throw [StopQuietly]::new("There is already a farm in $Target. Use ""Set up one-click update"" and then ""Update BambuFarm"" for a new version.")
        }
        if ((Test-Path -LiteralPath $Target) -and @(Get-ChildItem -LiteralPath $Target -Force).Count) {
            throw [StopQuietly]::new("$Target is not empty. Choose a new or empty folder.")
        }
        if (-not $From) {
            Info '[N] Start a new farm   [M] Move an existing farm here'
            if ((Read-Choice 'N or M' @('N', 'M')) -eq 'M') { $From = "$(Read-Host '   Folder of the old farm (it has compose.yml and data in it)')" }
        }
        $moved = [bool]$From
        if ($moved) { Move-Farm } else { New-Farm }
        $ip = $lanIp

        & (Join-Path $PSScriptRoot 'update-live.ps1') -Setup -ProdPath $Target -Yes
        Step 'Installed'
        $url = 'https://localhost:8081/'
        Ok "The farm is at $url$(if ($ip) { "  (from other devices: https://${ip}:8081/)" })"
        if (-not $moved) {
            Info 'The browser warns about the certificate, because this computer made it itself. Choose Advanced, then continue.'
            Info 'Log in as "admin" with the password you chose, and add your printers under Settings.'
            try { Start-Process $url } catch { Info 'Open that address in a browser.' }
            Info 'X1 and H2 cameras need one more step. Add those printers and restart the app from Settings first.'
            if ((Read-Choice 'Connect X1 and H2 cameras now? Y or N (N if you have none)' @('Y', 'N')) -eq 'Y') { Connect-Cameras }
        }
    }
} catch {
    $exit = 1
    if ($_.Exception -is [StopQuietly]) { Write-Host "`n   $($_.Exception.Message)" -ForegroundColor Yellow }
    else { Write-Host "`n   $($_.Exception.Message)" -ForegroundColor Red }
} finally {
    Set-Location $here
}
Read-Host "`nPress Enter to close" | Out-Null
exit $exit
