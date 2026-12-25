# BambuFarm desktop widget (Rainmeter)

A [Rainmeter](https://www.rainmeter.net/) skin that puts the farm on a Windows desktop. It works on any PC that can open the farm in a browser. It has two views in the same place on the desktop: **compact** (a ring per printer) and **full** (a row per printer, plus counts and alerts). Click the chevron at the top right, or right-click > *Switch to the … view*, to swap between them. Installing loads the compact view.

**Compact** (`Compact.ini`): the farm's one-line status under PRINT FARM (coloured by urgency), then a ring per printer:
- **Printing:** a green progress ring with the percent, "Done 17:19" and the time left.
- **Paused:** a pause icon.
- **Bed not cleared:** a full amber ring with a check.
- **Failed:** a red ring with a cross.
- **Held:** a red ring with a lock, and the reason.
- **Fault:** a red ring with a warning, and the farm's first words about it.
- **Idle:** an empty ring and what's queued. **Offline:** "Off".

Under each ring are the AMS slots as dots in their filament colours: hollow is an empty slot, grey is a spool whose colour hasn't been read, and a white ring marks the slot feeding the current print. The external spool comes last. The panel widens to fit the printers.

**Full** (`BambuFarm.ini`):

- **Header:** the farm's one-line status (the same sentence as the header chip), coloured by how urgent it is, and the time of the last update.
- **Counts:** open orders, how many need you, how many are ready to ship, jobs waiting for a printer, and prints done today (shown as `done/failed` once one fails).
- **One row per printer** (up to 8), sorted by name: its state (`63% · 2h 22m`, IDLE, CLEAR BED, HELD, NEEDS YOU, OFFLINE…), the job and when it will finish, and a progress bar while it prints. Idle printers show the farm's own line ("Free · 2 queued", "Held: clogged 7d…").
- **Alerts** from the last 6 hours: up to 3 failures, AMS retries, skipped orders and blocked dispatches.

**Errors that need you flash** in both views: a printer fault, a failed print, and a held printer. They blink red once a second, along with the header when the farm's status is red. `Flash=0` in `Settings.inc` stops all flashing. `FlashHeld=0` stops only held printers, which stay held until you press Release hold. Amber states (bed not cleared, paused) stay steady.

Click the title or a printer to open the Overview. Click the order counts to open Orders, Queued to open the print queue, Done to open History, or an alert to open Notifications. Right-click for **Open the farm**, **Edit settings** and **Update now**. If the farm can't be reached, the skin keeps the last data, greyed out, and the header says why.

The skin only reads: its token can see the farm but not control it.

## Setup

1. **Make a token on the farm PC** and restart the farm (deploying restarts it). In PowerShell:
   ```powershell
   $b = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
   $t = ($b | ForEach-Object { $_.ToString('x2') }) -join ''
   Add-Content C:\Bambu-Farm-Data\bambu-liveview\data\.env "`nbambu.desktop.token=$t"
   $t | Set-Clipboard
   ```
   The token is now on the clipboard. It is a secret: keep it in `.env` and the skin's `Settings.inc` only.
2. **Install the skin** on the PC you use: double-click `BambuFarm-<version>.rmskin` (build it with `python build.py`, or use the copy you were sent) and click Install. Rainmeter loads it.
3. **Right-click the skin > Edit settings**, paste the token after `Token=`, check `FarmURL` (the address you open the farm at, with no trailing slash), save, then right-click > **Refresh skin**.

`Settings.inc` also sets:
- the update interval (`Refresh`, in seconds, default 15);
- the size (`Scale`: 1.25 or 1.5 on high-DPI screens);
- the full view's width and the background opacity;
- the clock (`Clock=24` or `12`);
- flashing (`Flash`, `FlashHeld`).

Installing a newer `.rmskin` keeps your values and adds any new settings.

**What the header says when something is wrong:**

| Header | Meaning |
| --- | --- |
| Add the farm token: right-click > Edit settings | `Token` in `Settings.inc` is not filled in yet; nothing is fetched |
| The farm refused the token in Settings.inc | The token doesn't match `bambu.desktop.token` (or the farm wasn't restarted after adding it) |
| Feed is off: set bambu.desktop.token on the farm | The farm has no token configured, or one under 24 characters |
| Not a farm feed - check FarmURL | Something answered, but not the farm (wrong address or port) |
| Use the host name in FarmURL, not an IP (certificate) | `FarmURL` is `https://<IP address>…`. The certificate is for the host name, so Windows refuses the connection (a browser lets you click past this; Rainmeter can't). Use `https://farm.example.com:8081`. If that name doesn't reach the farm from inside your network, add `192.168.1.60 farm.example.com` to `C:\Windows\System32\drivers\etc\hosts` on that PC |
| Can't reach the farm - showing 3:12 PM | No connection: farm down, PC offline, or the certificate has expired. The rows show the last good update |

A wrong token is logged on the farm as `Desktop feed: rejected a request from …`, at most once every 10 minutes.

## How it works

- Both `.ini` files have the same WebParser measure that fetches `FarmURL/api/desktop` every `Refresh` seconds. It sends `Authorization: Bearer <Token>`, so the token never appears in a URL or a log.
- `@Resources/BambuFarm.lua` parses the feed and lays out every meter for the view in `Mode`:
  - in the full view, rows are taller while printing (to fit the bar), unused rows and the alerts block are hidden, and the panel grows to fit;
  - in the compact view, the rings are Shape arcs from 12 o'clock.

  Its `Update()` runs every second and blinks the meters that need you. `Toggle()` switches views with `!ActivateConfig`. - **Non-ASCII text:** Rainmeter passes Lua strings through the Windows ANSI code page, so an icon sent from the script arrives as three broken characters (squares). The script therefore sends only ASCII:
  - the icons (Segoe MDL2 Assets glyphs) are fixed meters in the `.ini` files, which are saved as UTF-16 LE with a BOM (Rainmeter's encoding for Unicode skins), and the script only shows and hides them;
  - the middle dot comes from the skins' `Dot` variable.

  `test_skin.py` checks this.
- `build.py` generates `BambuFarm.ini` (8 printer rows, 3 alert lines) and `Compact.ini` (8 rings, up to 10 tray dots each) and packages `dist/BambuFarm-<version>.rmskin`. That file is a zip of `RMSKIN.ini` plus `Skins/BambuFarm/…`, followed by Rainmeter's 16-byte footer. `RMSKIN.ini` lists `Settings.inc` under `VariableFiles`, so upgrades keep your values. Edit `build.py`, not the `.ini`.

### The feed

`GET /api/desktop` (`DesktopFeedService`, `DesktopFeedServlet`) returns `text/plain`, one record per line, with fields split by `|`. The farm replaces any `|` inside a field with `/`.

```
v|1
time|15:49|2026-12-10T15:49:03-05:00
farm|WARN|P1S-2 bed not cleared · 4 waiting                 tone: BAD WARN OK QUIET
stats|6|1|2|2|4|9|1|1                                        open, need you, ready, printing, waiting jobs, done today, failed today, free printers
p|H2D|OK|PRINTING|Corner Shelf Bracket L|63|142|Corner Shelf Bracket L · free in 2h 22m|111111,1A1A1A,D32F2F,9E9E9E,-,xFFFFFF|2
                                                             name, tone, state, job, percent, minutes left, the farm's line,
                                                             AMS slots (RRGGBB, ? no colour, - empty; x = external spool),
                                                             index of the slot feeding the print (-1 none)
a|15:10|P1S-2|ams_retry|AMS feed jam on tray 2 - retried     up to 3, last 6 hours, newest first
end
```

The states are PRINTING, PAUSED, CLEAR_BED, FAILED, HELD, FAULT, IDLE, OFFLINE and OTHER. The skin treats a feed without `end` as incomplete and ignores it. Anything else could use the same feed, e.g. `curl -H "Authorization: Bearer <token>" https://<farm>/api/desktop`.

## Testing

`test_skin.py` runs the real `BambuFarm.lua` in Lua 5.1 (the version Rainmeter uses) against sample feeds. A stand-in for Rainmeter records every option the script sets. It checks rows, bars, colours, counts and alerts, plus the offline, wrong-token, feed-off, cut-off-feed and no-token cases and `Scale`. For the compact view it checks rings, arcs, icons, tray dots and the active-slot ring. It also checks flashing with `Flash` and `FlashHeld`, and the view switch. It also draws previews to `dist/preview-*.png`. Fonts in the previews are stand-ins, since Segoe UI is Windows-only.

```
pip install lupa cairocffi
python build.py
python test_skin.py                 # 44 checks
curl -s -H "Authorization: Bearer <token>" https://<farm>/api/desktop > feed.txt
python test_skin.py feed.txt        # also the live feed
```

The farm side is covered by `DesktopFeedTest` (format, cleaning, trays, token check). Last run Dec 10, 2026: 46/46 skin (with a live feed), 96/96 farm tests. Both views have run in Rainmeter. 1.1.1 fixes the icons, which showed as squares in 1.1.0.
