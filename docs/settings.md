# All settings

Everything here can be changed in the app, under **Settings > App settings** and **Settings > Printers** (admins only). Both pages edit `.env` in the data folder, so you can also edit that file by hand.

- Changes take effect after a restart. **Restart now** in the app does that.
- A save is refused if the app couldn't start with the result.
- Each save keeps the old file beside it as `.env.backup-<time>`, the last 20. They contain secrets too.
- Saved passwords, tokens and access codes are never sent to the browser. Passwords for the app are stored as bcrypt hashes when you set them there.
- A value set by a `-D` flag or an environment variable wins over the file.
- In `.env`, write `$$` for a dollar sign that is followed by `{` or another `$`.

Times are written like `30s`, `5m` or `1h`.

## Smallest working file

```properties
quarkus.http.host=0.0.0.0
quarkus.http.port=8080

bambu.users.admin.password=CHANGE_ME
bambu.users.admin.role=admin

bambu.printers.printer1.name=P1S
bambu.printers.printer1.model=p1s
bambu.printers.printer1.ip=192.168.1.50
bambu.printers.printer1.device-id=SERIAL_NUMBER
bambu.printers.printer1.access-code=ACCESS_CODE
```

`printer1` is an id you choose: lower-case letters and digits, one per printer.

## General

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.dark-mode` | Dark theme | `false` | Used for users who have no choice of their own. |
| `bambu.auto-login` | Skip the login page | `false` | Everyone who can open the app is an admin. Only for a network you trust. |
| `bambu.refresh-interval` | Page refresh | `1s` | How often open pages update. 2s halves the load if pages feel slow. |
| `bambu.time-zone` | Time zone |  | When a day starts and ends, and when timed things such as the daily digest happen. Empty uses the zone of the container or computer. |
| `bambu.currency-symbol` | Currency symbol | `$` | Shown with costs. |
| `bambu.cost-per-kg` | Filament price per kg | `0` | Used for the cost of a print and for Profit. 0 shows filament as free. |
| `bambu.menu-left-click` | Open menus with left click | `true` | Off means right click. |
| `bambu.dashboard.filament-full-name` | Full filament names on the dashboard | `true` | Off shows the type only, such as PLA. |
| `bambu.move-xy` | X/Y jog speed | `5000` | In mm per minute. |
| `bambu.move-z` | Z jog speed | `3000` | In mm per minute. |
| `bambu.use-bouncy-castle` | SD card access for X1 and H2 printers | `false` | Those printers refuse the SD card browser and uploads without it. Java must also be started with -Djdk.tls.useExtendedMasterSecret=false. |

## Cameras

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.remote-view` | Printer cameras | `true` | Off turns off every camera in the app. |
| `bambu.dashboard.remote-view` | Cameras on the dashboard | `true` | Off still shows them on a printer's own page. |
| `bambu.live-view-url` | Live video address |  | Where the app finds the camera relay's live video, for example /_camerastream/ |
| `bambu.mediamtx-rtsp-url` | Camera relay for AI snapshots |  | For example rtsp://mediamtx:8554. Empty connects to the printer directly. |
| `bambu.mediamtx-api-url` | Camera relay control address |  | For example http://mediamtx:9997. Lets the app add printers to the relay and reconnect a frozen camera. |
| `bambu.mediamtx-api-user` | Camera relay user |  | For the control address. |
| `bambu.mediamtx-api-pass` | Camera relay password |  | For the control address. |
| `bambu.mediamtx-sync` | Keep the camera relay up to date | `true` | Adds, changes and removes X1 and H2 cameras in the relay as you do so here. Off leaves that to printers.env. |
| `bambu.ffmpeg-path` | ffmpeg program | `ffmpeg` | Takes AI snapshots from X1 and H2 cameras. A full path if it isn't on the system path. |

## Printing

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.auto-start-settle` | Wait before auto-start | `3m` | How long a printer must sit ready before the next queued print may start. |
| `bambu.batch-print.skip-same-size` | Skip uploads already on the SD card | `true` | Compares file sizes. |
| `bambu.batch-print.timelapse` | Timelapse | `true` | Starting choice when you print from the app. |
| `bambu.batch-print.bed-levelling` | Bed levelling | `true` | Starting choice when you print from the app. |
| `bambu.batch-print.flow-calibration` | Flow calibration | `true` | Starting choice when you print from the app. |
| `bambu.batch-print.vibration-calibration` | Vibration calibration | `true` | Starting choice when you print from the app. |
| `bambu.batch-print.enforce-filament-mapping` | Require matching filament | `true` | Refuses a print whose filament isn't mapped to a loaded slot. |

## AI checks

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.ollama.url` | Ollama server |  | Optional. For example http://192.168.1.20:11434. Empty means no AI checks: with auto-start on, the next print then starts after you press Bed cleared. |
| `bambu.ollama.fallback-url` | Second Ollama server |  | Used only when the first can't be reached. Run the same model on it. |
| `bambu.ollama.model` | Vision model | `gemma3:12b` | A model picked on the AI checks page wins over this one. |
| `bambu.ollama.clear-confidence` | How sure a clear bed must be | `90` | In percent, for the check before a print starts. Below 90, a print could start on top of a part. |
| `bambu.ollama.think` | Let the model think |  | Leave unset for gemma3. Thinking models such as gemma4 need Off. |
| `bambu.ollama.keep-alive` | Keep the model loaded |  | For example 1h, or -1 for always. Empty leaves it to Ollama. |
| `bambu.ollama.timeout` | Time limit per check | `60s` | Allow for loading the model. |
| `bambu.ollama.light-settle` | Wait after switching the light on | `10s` | P1 cameras adapt slowly, so don't shorten this without testing. |
| `bambu.ollama.two-pass-bed-check` | Check a clear bed twice | `true` | A second photo must agree before a print may start. Off starts prints on one answer. |
| `bambu.ollama.empty-plate-check` | Check for an empty plate after a print | `true` | An empty plate is recorded as Empty and the printer is held. |
| `bambu.ollama.failure-check-interval` | Time between failure checks | `5m` | For printers that are printing. |
| `bambu.ollama.pause-on-failure` | Pause a failed print | `true` | Off only sends an alert. |
| `bambu.ollama.failure-confirm-delay` | Wait before confirming a failure | `12s` | A second photo is checked after this. |
| `bambu.ollama.first-layer-delay` | Give up on the first-layer check after | `30m` | A limit, not a wait. Long preheats need 30m. |
| `bambu.ollama.first-layer-max-layer` | Last layer that counts as first | `3` | Later than this, the first-layer check is skipped. |
| `bambu.ollama.presence-check-min-layer` | Look for a part from layer | `40` | Alerts if the plate looks empty during a print. 0 turns it off. |
| `bambu.ollama.plate-watch` | Watch the start of a print on P1 printers | `true` | Alerts if no plastic lands on the plate. Never pauses, and works without Ollama. Once used, the switch under AI checks, Safety wins over this one. |
| `bambu.ollama.extrusion-check-layers` | Layers between clog checks | `0` | 0 turns it off. It raised false alarms when it was tried. |
| `bambu.bed-diff.crop-left` | Bed area: left edge | `0.146` | As a fraction of the camera picture, 0 to 1. Defaults suit a P1. |
| `bambu.bed-diff.crop-top` | Bed area: top edge | `0.407` | As a fraction of the camera picture, 0 to 1. |
| `bambu.bed-diff.crop-right` | Bed area: right edge | `0.896` | As a fraction of the camera picture, 0 to 1. |
| `bambu.bed-diff.crop-bottom` | Bed area: bottom edge | `1.0` | As a fraction of the camera picture, 0 to 1. |

## Alerts

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.notifications.webhook-url` | Webhook address |  | Discord, ntfy or your own. Treated as a password, because anyone who has it can post. |
| `bambu.notifications.webhook-format` | Webhook format | `json` | Pick discord for a Discord webhook. |
| `bambu.notifications.base-url` | This app's address |  | For example https://farm.example.com:8081. Adds buttons to alerts that open the right page. |
| `bambu.notifications.mqtt.url` | MQTT broker |  | For example tcp://192.168.1.10:1883, for Home Assistant. |
| `bambu.notifications.mqtt.username` | MQTT user |  |  |
| `bambu.notifications.mqtt.password` | MQTT password |  |  |
| `bambu.notifications.mqtt.topic` | MQTT topic | `bambufarm` | Events go to topic/printer/event. |
| `bambu.notifications.certificate-days` | Certificate warning | `21` | Days before the HTTPS certificate ends that alerts start. They repeat at 7, 3 and 1 days. 0 turns them off. |
| `bambu.digest-cron` | Daily digest schedule |  | A Quartz schedule such as 0 0 7 * * ?. Setting a time on the Alerts page is easier. |

## Etsy

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.etsy.client-id` | API key (keystring) |  | From etsy.com/developers/your-apps |
| `bambu.etsy.shared-secret` | Shared secret |  |  |
| `bambu.etsy.shop-id` | Shop ID |  | The number, not the name. |
| `bambu.etsy.redirect-uri` | Sign-in return address |  | This app's address followed by /etsy-oauth-callback, as registered with Etsy. When pasting, any https address works, and empty means https://localhost/etsy-oauth-callback |
| `bambu.etsy.paste-sign-in` | Finish sign-in by pasting | `false` | For an app without an https address. You copy the address of the last sign-in page into the app. Off lets Etsy open the app directly. |
| `bambu.etsy.poll-interval` | Look for orders every | `10m` |  |
| `bambu.etsy.timeout` | Time limit per request | `30s` |  |
| `bambu.etsy.order-url` | Order link | `https://www.etsy.com/your/orders/sold?order_id={id}` | {id} becomes the order number. |

## eBay

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.ebay.client-id` | App ID (client ID) |  | From developer.ebay.com/my/keys |
| `bambu.ebay.client-secret` | Cert ID (client secret) |  |  |
| `bambu.ebay.ru-name` | RuName |  | The name eBay gives your sign-in return address, not the address itself. |
| `bambu.ebay.paste-sign-in` | Finish sign-in by pasting | `false` | For an app without an https address. You copy the address of the last sign-in page into the app. Off lets eBay open the app directly. |
| `bambu.ebay.marketplace-id` | Marketplace | `EBAY_US` | For example EBAY_US, EBAY_GB or EBAY_AU. |
| `bambu.ebay.sandbox` | Use eBay's test site | `false` | Real orders don't appear there. |
| `bambu.ebay.poll-interval` | Look for orders every | `10m` |  |
| `bambu.ebay.timeout` | Time limit per request | `30s` |  |
| `bambu.ebay.order-url` | Order link | `https://www.ebay.com/sh/ord/details?orderid={id}` | {id} becomes the order number. |

## Bambu Cloud

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.cloud.enabled` | Connect through Bambu Cloud | `false` | Off connects to each printer on your network. |
| `bambu.cloud.username` | Cloud user |  | u_ followed by your user number. |
| `bambu.cloud.token` | Cloud access token |  | Bambu's tokens expire after about three months. |
| `bambu.cloud.url` | Cloud address | `ssl://us.mqtt.bambulab.com:8883` |  |

## Agents and desktop widget

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.mcp.read-token` | Agent token, read only |  | A long random value. Empty turns the agent connection off. |
| `bambu.mcp.control-token` | Agent token, read and control |  | Also allows pausing, stopping and starting prints. |
| `bambu.mcp.lite-token` | Token for local models |  | Works only on /mcp-lite. |
| `bambu.mcp.tls-check` | Certificate to watch | `nginx:443` | Host and port of the web server that has the HTTPS certificate. The Certificate page, its alerts and the health check look there. |
| `bambu.mcp.clock-check-url` | Clock check address | `https://www.cloudflare.com/` | The health check compares the app's clock with this site's. |
| `bambu.desktop.token` | Desktop feed token |  | At least 24 characters. Empty turns the feed off. |

## Data and backups

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `bambu.backup.dir` | Backup folder |  | Empty keeps backups beside the data. Another drive also protects against losing the disk. |
| `bambu.backup.keep` | Daily backups to keep | `14` | 0 turns the nightly backup off. |
| `bambu.batch-print.library` | Print library folder | `bambu-library` | Changing a file or folder here doesn't move what is already in the old one. |
| `bambu.maintenance-file` | Maintenance file | `bambu-maintenance.json` | Print hours and tasks. Many of the app's other data files are kept in the same folder. |
| `bambu.history-file` | Print history file | `bambu-history.json` |  |
| `bambu.queue-file` | Print queue file | `bambu-queue.json` |  |
| `bambu.etsy.token-file` | Etsy sign-in file | `bambu-etsy-tokens.json` |  |
| `bambu.etsy.mapping-file` | Etsy listings file | `bambu-etsy-mappings.json` |  |
| `bambu.ebay.token-file` | eBay sign-in file | `bambu-ebay-tokens.json` |  |
| `bambu.ebay.mapping-file` | eBay listings file | `bambu-ebay-mappings.json` |  |

## Each printer

Written as `bambu.printers.<id>.<setting>`.

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `name` | Name |  | Shown everywhere. History, print hours, queues and stock are kept under it. |
| `model` | Model | `unknown` |  |
| `ip` | IP address |  | On the printer: Settings, then Network. Give it a fixed address in your router. |
| `device-id` | Serial number |  | On the printer or in Bambu Studio's device page. |
| `access-code` | Access code |  | On the printer, next to its IP address. |
| `enabled` | Use this printer | `true` | Off leaves it out completely after a restart. |
| `use-ams` | Print from the AMS | `true` | Starting choice for prints on this printer. |
| `timelapse` | Timelapse | `true` | Starting choice for prints on this printer. |
| `bed-levelling` | Bed levelling | `true` | Starting choice for prints on this printer. |
| `flow-calibration` | Flow calibration | `true` | Starting choice for prints on this printer. |
| `vibration-calibration` | Vibration calibration | `true` | Starting choice for prints on this printer. |
| `stream.enabled` | Camera | `true` | Off turns this printer's camera off in the app. |
| `stream.live-view` | Live video through the camera relay | `false` | Needed for X1 and H2 cameras. Leave off for P1 and A1. |
| `tasmota` | Smart plug address |  | A Tasmota plug, for example http://192.168.1.50 |
| `tasmota-channel` | Smart plug outlet |  | Only for a power strip: 1, 2, 3 and so on. |
| `username` | Printer user | `bblp` | bblp on every Bambu printer. |
| `stream.port` | Camera port | `6000` |  |
| `stream.url` | Camera address |  | Empty builds it from the IP address, or from the live video address. |
| `stream.watch-dog` | Restart the camera after no picture for | `5m` |  |
| `mqtt.port` | Status port | `8883` |  |
| `mqtt.url` | Status address |  | Empty builds it from the IP address and port. |
| `mqtt.report-topic` | Status topic |  | Empty builds it from the serial number. |
| `mqtt.request-topic` | Command topic |  | Empty builds it from the serial number. |
| `mqtt.full-status` | Ask for a full status every | `10m` |  |
| `mqtt.capture-requests` | Log commands sent to this printer | `false` | For troubleshooting. Turn it off afterwards. |
| `ftp.port` | File transfer port | `990` |  |
| `ftp.url` | File transfer address |  | Empty builds it from the IP address and port. |
| `ftp.log-commands` | Log file transfers | `false` | For troubleshooting. |

## Users

Written as `bambu.users.<name>.<setting>`.

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `role` | Role |  | admin can do everything, normal can only look. |
| `password` | Password |  |  |
| `dark-mode` | Dark theme |  | Unset follows the app's setting. |

## Web server and log

These belong to Quarkus, which the app runs on. The defaults are Quarkus's own unless shown; the installers set some of them.

| Setting | Name in the app | Default | What it does |
|---|---|---|---|
| `quarkus.http.host` | Listen on |  | 0.0.0.0 accepts other devices, 127.0.0.1 only this computer. |
| `quarkus.http.port` | Port |  | In Docker, the web proxy expects the current port. Changing only this one cuts off the app. |
| `quarkus.http.limits.max-body-size` | Largest upload | `20M` | For example 200M. A web proxy in front has its own limit. |
| `quarkus.http.http2` | HTTP/2 |  | Leave as it is unless you have a reason to change it. |
| `quarkus.http.ssl-port` | HTTPS port |  | Used only with a certificate below. |
| `quarkus.http.insecure-requests` | Plain HTTP requests |  | redirect sends them to HTTPS. |
| `quarkus.http.ssl.certificate.files` | Certificate file |  | PEM format. |
| `quarkus.http.ssl.certificate.key-files` | Certificate key file |  | PEM format. |
| `quarkus.http.ssl.certificate.key-store-file` | Key store file |  | Instead of the two PEM files. |
| `quarkus.http.ssl.certificate.key-store-password` | Key store password |  |  |
| `quarkus.log.file.enable` | Write a log file |  |  |
| `quarkus.log.file.path` | Log file |  |  |
| `quarkus.log.category."com.tfyre".level` | Log detail |  | INFO is normal. DEBUG writes much more. |

## Preheat presets

Preheat presets are at the end of **Settings > App settings**. Without any, the app offers Off, PLA and ABS. In the file, each has a name, a bed and a nozzle temperature:

```properties
bambu.preheat[0].name=PETG 70/250
bambu.preheat[0].bed=70
bambu.preheat[0].nozzle=250
```

## Kept somewhere else

- **The camera relay's own options,** such as the address it offers live video on, are in `mediamtx.env`. Its printers come from the app. See [Docker farm](docker-farm.md).
- **Switches on the app's pages,** such as Auto-Queue, quiet hours and which alerts are sent, are kept in the data folder, not in `.env`.
