# Docker farm

Three containers run the farm: `bambuweb` (the app), `nginx` (HTTPS, on port 8081) and `mediamtx` (the camera relay for X1 and H2 printers). The scripts here are for Windows with Docker Desktop. The default farm folder is `C:\Bambu-Farm-Data\bambu-liveview`.

| In the farm folder | What it is |
|---|---|
| `data\` | Everything the app remembers: `.env` (settings), orders, queue, history, library, sign-ins |
| `bambu-web.jar`, `BUILD.txt` | The app, and which build it is |
| `compose.yml`, `reverse-proxy.conf` | The containers and the web server |
| `cert.pem`, `key.pem` | The HTTPS certificate the farm started with |
| `data\https\` | A certificate added in the app, with its key |
| `nginx-certificate.sh` | Starts the web server and loads an added certificate |
| `mediamtx.yml`, `mediamtx.env`, `printers.env`, `printers.list` | The camera relay. The last two hold access codes, and are only needed without the relay's control address |
| `update-backups\` | Copies made before each update |

## Install

Unzip `BambuFarm-Server-<version>.zip` and double-click **Install BambuFarm server**. It offers two choices.

- **New farm.** It asks for a password (8 characters or more), makes a self-signed certificate, starts the containers and puts the update shortcuts on the desktop. Add printers in the app afterwards.
- **Move a farm.** It copies an existing farm folder from another computer, a share or a USB disk. See [Moving](#move-to-another-computer).

It never writes into a farm that is already there.

## X1 and H2 cameras

These cameras go through the relay. The app keeps the relay's printers up to date:

1. On the printer, switch on **LAN Mode Liveview**, then restart the printer.
2. In the app, under **Settings > Printers**, add it, or edit it and switch on **Live video through the camera relay**. Then restart the app.

Within a minute, the **Printers** page says whether its camera is connected, and if not, why. A new address or access code reaches the relay the same way. So does the new certificate a printer has after a firmware update. The relay forgets what the app told it when it restarts, and the app tells it again. P1 and A1 cameras need none of this.

The app does this through the relay's control address (`bambu.mediamtx-api-url`, `-user` and `-pass`), which a farm made by the installer has. It has no control over Docker. Cameras that you set up in the relay by hand, with another source than the printer itself, are left alone.

**Without the control address,** or with **Keep the camera relay up to date** switched off, the relay goes by `printers.env`. Run `.\install-live.ps1 -Cameras` in the unzipped kit or the project folder after you add such a printer, change its access code or update its firmware. The old files can stay when you switch: the app corrects what is outdated in them.

Live video uses port 8189 (TCP and UDP) as well as 8081. If only live video fails, check that `MTX_WEBRTCADDITIONALHOSTS` in `mediamtx.env` lists the address you open the farm at.

## Update and undo

Double-click **Set up one-click update** once. It puts two shortcuts on the desktop.

**Update BambuFarm**

1. shows the installed and new version, and asks;
2. builds and tests the new version while the farm keeps running. With a kit there is nothing to build;
3. checks what is printing, and offers to wait if a print has 15 minutes or less to go;
4. backs up the app, settings, certificates and data files to `update-backups\`;
5. installs the new version and checks that it answers. If it doesn't, the old one goes back.

The newest five backups are kept. They contain `.env` and the certificate key, so keep them as safe as the farm folder.

**Undo BambuFarm update** returns to the version before. Orders, history and settings stay as they are now.

To update a computer that only has a kit, unzip the newer kit, double-click **Set up one-click update** in it, then use the shortcut.

## Move to another computer

1. Turn the old farm off and keep it off: run `docker compose down` in its folder. Two farms on the same printers both take orders and both start prints.
2. On the new computer, run the installer, choose to move a farm, and point it at the old folder.
3. In `data\.env`, check addresses that may have changed, above all `bambu.ollama.url`. Ollama isn't part of the farm folder.
4. If you use it, set up the heartbeat task again on the new computer.

## HTTPS

A new farm has a self-signed certificate, so each browser warns once. **Settings > Certificate** shows which one is in use, how long it lasts and whether browsers accept it.

**To replace it,** drop the new certificate and its private key there. Before anything changes, the app checks that the key fits, that the certificate is valid now, that it covers the address you use, and that its chain is complete. The web server then tests and loads it while the farm keeps running. If it isn't in use after 25 seconds, the old one goes back. **Go back to it** returns to the one before.

A farm set up before December 25, 2026 needs one step first: double-click **Set up certificate page** in the project folder or kit. It restarts only the web server.

The added certificate and its key are in `data\https\`, which the web server can only read. They aren't in the app's own backups. The app never shows or logs the key.

By hand: replace `cert.pem` and `key.pem` in the farm folder (PEM format, with the full chain in `cert.pem`) and run `docker compose restart nginx`. The newer of the two wins: your files, or the one added in the app.

Nothing here renews a certificate. Alerts start 21 days before it ends (**Certificate warning** in App settings), and the daily digest names it too.

Browsers need HTTPS to show notifications and to install the farm as an app. The farm's web server also marks its sign-in cookies as HTTPS-only, so signing in from another device doesn't work over plain HTTP.

## Backups

The app writes one zip a day with its data files and keeps the last 14, by default in `data\backups`. Set **Backup folder** to another drive to survive a lost disk.

- **In the nightly zip:** queues, mappings, stock, orders, history and shop sign-ins.
- **Not in it:** `.env`, the HTTPS certificate, the print library and the thumbnail projects. Back up the whole `data\` folder for those.
- **Download backup** under **Settings > Printer connections** includes the print library, but not `.env`.

## Keep it running

Docker restarts a container that stops, but not one that hangs. `heartbeat.ps1` can check the farm and restart what doesn't answer. Try it first with `.\heartbeat.ps1 -WhatIf`, which changes nothing. Then, from an administrator prompt:

```powershell
schtasks /create /tn "BambuFarm heartbeat" /sc minute /mo 5 /rl HIGHEST `
    /tr "powershell.exe -NoProfile -ExecutionPolicy Bypass -File C:\path\to\heartbeat.ps1"
```

It acts after three failed checks in a row, and not during a print unless you add `-IgnorePrinting`. It sends no alert: a farm that is down can't report itself.

## Time zone

Choose it under **Settings > App settings > General > Time zone**. Until you do, `TZ` in `compose.yml` counts, which the installer sets. With neither, the app counts days in UTC: "done today" resets in the evening and the daily digest arrives at the wrong hour.

## Larger uploads

A new farm's app accepts files up to 300 MB, but the web server in front stops at 20 MB. To upload bigger files, raise `client_max_body_size` in `reverse-proxy.conf` and run `docker compose restart nginx`.

## Setting it up by hand

On Linux, or without the scripts, use the examples in [`docker/bambu-liveview`](../docker/bambu-liveview/README.md).
