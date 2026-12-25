# BambuFarm

Run your Bambu Lab printers from one web page: watch them, queue prints, and turn Etsy and eBay orders into print jobs. It talks to the printers over your own network.

BambuFarm is a fork of [TFyre/bambu-farm](https://github.com/TFyre/bambu-farm), which provides the printer connection, dashboard and batch printing it is built on. The order handling, automation, camera checks, stock and Windows installer were added here.

![The Printers page, with four demo printers](docs/images/printers.jpg)

*Demo data. With cameras connected, each card shows the live picture.*

## What it does

- **Printers:** status, temperatures, AMS slots, camera, light, speed, pause and stop for every printer. There is a full-screen Overview for a wall display, and a Farm page made for phones.
- **Printing:** a library of sliced files with one slice per printer type, batch printing, a queue per printer, and an SD card browser.
- **Orders:** open Etsy and eBay orders in one list. Map a listing to its files once, and repeat orders can queue themselves on a printer that has the right filament.
- **Automation:** the next job starts when the bed is clear. You confirm that with **Bed cleared**, or a local AI model checks the camera.
- **Problem alerts:** failed prints, printer faults, paused prints, beds waiting to be cleared and late eBay packages, sent to Discord, ntfy, MQTT (Home Assistant) or your own webhook.
- **Shop:** on-hand stock, a planner that prints best sellers while the farm is idle, profit per listing, spools, and a thumbnail maker.
- **Upkeep:** print history, print hours and maintenance tasks, nightly backups.

| Printer | Model setting | Camera |
|---|---|---|
| X1 Carbon, X1 | `x1c` | Through the camera relay |
| X1E | `x1e` | Through the camera relay |
| P1S, P1P | `p1s`, `p1p` | Direct |
| A1, A1 mini | `a1`, `a1mini` | Direct |
| H2D | `h2d` | Through the camera relay |

The relay comes with both versions below. Day to day, BambuFarm has run with P1S, P1P and H2D printers. It hasn't been tried with a real X1 or A1 printer yet.

## Before you start

On each printer's screen:

1. Note the **IP address** and **access code** in the network settings, and give the printer a fixed address in your router.
2. For an X1 or H2D camera, switch on **LAN Only Liveview** (also called LAN Mode Liveview).
3. Newer firmware accepts commands from other apps only in **LAN Only mode** with **Developer Mode** on. Without it you can watch a printer, but starting or pausing a print is refused.

LAN Only mode turns off Bambu's cloud and the Handy app for that printer. Developer Mode lets anything on your network that has the access code control it.

Printers without a memory card in the slot can't receive prints from BambuFarm.

## Install

There are two versions of the same app. Use only one of them for the same printers: two farms would both start prints.

| | Windows app | Docker farm |
|---|---|---|
| Good for | One PC, trying it out, a few printers | A farm that runs all the time |
| Needs | 64-bit Windows 10 or 11 | Docker Desktop on Windows |
| Opens at | `http://localhost:8484` | `https://localhost:8081` |
| Updates | Run the newer installer | **Update BambuFarm** on the desktop |

Both are under [Releases](../../releases).

### Windows app

1. Download `BambuFarm-Setup-<version>.exe` and run it. It needs no admin rights, Java or Docker. It isn't signed, so Windows shows a warning: choose **More info**, then **Run anyway**.
2. A setup page opens in the browser. Add your printers, use **Test connection**, choose a password, and press **Save and start**.
3. Sign in as `admin`.

BambuFarm keeps running as an icon near the clock. Right-click it to open the app, change printers or the password, open the data folder, or start it with Windows. To use it from a phone or another PC, tick **Let phones and other PCs on my network open BambuFarm** on the setup page.

Settings and data are in `%LOCALAPPDATA%\BambuFarm`. Upgrades keep them, and the uninstaller asks before deleting them.

### Docker farm

1. Install [Docker Desktop](https://www.docker.com/products/docker-desktop/) and start it.
2. Download `BambuFarm-Server-<version>.zip`, unzip it, and double-click **Install BambuFarm server**.
3. Choose a new farm and a password. When it's done, open `https://localhost:8081` and sign in as `admin`. The certificate is self-made, so the browser warns once per device.
4. Add your printers under **Settings > Printers**, then restart the app when it asks.

The same installer can move a farm from another computer. X1 and H2D cameras need one more step. Both are in [the Docker guide](docs/docker-farm.md), with updates, undo, HTTPS and backups.

## First steps in the app

1. **Upload a file** under **Print**. Slice it in Bambu Studio and export the sliced plate as `.gcode.3mf`.
2. **Print it** from there, or send it to several printers at once.
3. **Set up alerts** under **Settings > Alerts**, and press **Send Test**.
4. **Connect a shop** under **Settings > Etsy** or **eBay**. See [Orders](docs/orders.md).
5. **Switch on auto-start** per printer under **Automation**, once you trust the queue. See [Automation and camera checks](docs/automation.md).

Almost everything can be changed under **Settings**. It edits one file, `.env`, in the data folder. Changes there take effect after a restart, and every save keeps the previous version.

## Documentation

| Guide | What's in it |
|---|---|
| [Docker farm](docs/docker-farm.md) | Installing, moving, updating, cameras, HTTPS, backups |
| [Orders](docs/orders.md) | Connecting Etsy and eBay, mapping listings, auto-queue, stock, profit |
| [Automation and camera checks](docs/automation.md) | Auto-start, the bed check, AI checks with Ollama, printer holds, retries |
| [Alerts and connections](docs/connections.md) | Discord, ntfy, MQTT, smart plugs, agents (MCP), the desktop widget |
| [All settings](docs/settings.md) | Every option, its default and its name in the app |
| [Troubleshooting](docs/troubleshooting.md) | Printers that don't answer, cameras, the H2D |
| [Building it yourself](docs/development.md) | Source, tests, the installers, running it as a Linux service |

## Security

- The app keeps printer access codes, shop sign-ins and tokens in its data folder. Treat that folder, and its backups, like a password.
- Don't put the app straight on the internet. Use a VPN such as Tailscale to reach it from outside.
- `admin` users can do everything. `normal` users can only look, at the Printers page, cameras, Overview, phone page and print history.
- Before you share or publish a changed copy of this code, run `tools/private-check.sh`. It looks for keys and tokens, and compares the files with your farm's own values.

## Credits and license

BambuFarm is based on [bambu-farm by TFyre](https://github.com/TFyre/bambu-farm) and, like the original, is licensed under the [Apache License 2.0](LICENSE.txt).

It also builds on [MediaMTX](https://github.com/bluenviron/mediamtx) and [FFmpeg](https://ffmpeg.org/) for video, [Quarkus](https://quarkus.io/) and [Vaadin](https://vaadin.com/) for the app, and the community's work on the printers' protocol, above all [OpenBambuAPI](https://github.com/Doridian/OpenBambuAPI), [xtouch](https://github.com/xperiments-in/xtouch) and [OrcaSlicer](https://github.com/SoftFever/OrcaSlicer), which is also the source of the printer images. The original web interface was inspired by [davglass/bambu-farm](https://github.com/davglass/bambu-farm).

BambuFarm isn't made or endorsed by Bambu Lab, Etsy or eBay.
