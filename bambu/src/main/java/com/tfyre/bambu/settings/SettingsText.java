package com.tfyre.bambu.settings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Names and explanations for the settings pages, in the order the pages show them. An option missing here still
 * appears, under a name made from its key and after the ones listed.
 */
final class SettingsText {

    record Text(String label, String help) {
    }

    /** key | name | explanation. Printer and user options carry a {@code printer:} / {@code user:} prefix. */
    private static final String TABLE = """
            bambu.dark-mode | Dark theme | Used for users who have no choice of their own.
            bambu.auto-login | Skip the login page | Everyone who can open the app is an admin. Only for a network you trust.
            bambu.refresh-interval | Page refresh | How often open pages update. 2s halves the load if pages feel slow.
            bambu.time-zone | Time zone | When a day starts and ends, and when timed things such as the daily digest happen. Empty uses the zone of the container or computer.
            bambu.currency-symbol | Currency symbol | Shown with costs.
            bambu.cost-per-kg | Filament price per kg | Used for the cost of a print and for Profit. 0 shows filament as free.
            bambu.menu-left-click | Open menus with left click | Off means right click.
            bambu.dashboard.filament-full-name | Full filament names on the dashboard | Off shows the type only, such as PLA.
            bambu.move-xy | X/Y jog speed | In mm per minute.
            bambu.move-z | Z jog speed | In mm per minute.
            bambu.use-bouncy-castle | SD card access for X1 and H2 printers | Those printers refuse the SD card browser and uploads without it. Java must also be started with -Djdk.tls.useExtendedMasterSecret=false.
            bambu.remote-view | Printer cameras | Off turns off every camera in the app.
            bambu.dashboard.remote-view | Cameras on the dashboard | Off still shows them on a printer's own page.
            bambu.live-view-url | Live video address | Where the app finds the camera relay's live video, for example /_camerastream/
            bambu.mediamtx-rtsp-url | Camera relay for AI snapshots | For example rtsp://mediamtx:8554. Empty connects to the printer directly.
            bambu.mediamtx-api-url | Camera relay control address | For example http://mediamtx:9997. Lets the app add printers to the relay and reconnect a frozen camera.
            bambu.mediamtx-api-user | Camera relay user | For the control address.
            bambu.mediamtx-api-pass | Camera relay password | For the control address.
            bambu.mediamtx-sync | Keep the camera relay up to date | Adds, changes and removes X1 and H2 cameras in the relay as you do so here. Off leaves that to printers.env.
            bambu.ffmpeg-path | ffmpeg program | Takes AI snapshots from X1 and H2 cameras. A full path if it isn't on the system path.
            bambu.auto-start-settle | Wait before auto-start | How long a printer must sit ready before the next queued print may start.
            bambu.batch-print.skip-same-size | Skip uploads already on the SD card | Compares file sizes.
            bambu.batch-print.timelapse | Timelapse | Starting choice when you print from the app.
            bambu.batch-print.bed-levelling | Bed levelling | Starting choice when you print from the app.
            bambu.batch-print.flow-calibration | Flow calibration | Starting choice when you print from the app.
            bambu.batch-print.vibration-calibration | Vibration calibration | Starting choice when you print from the app.
            bambu.batch-print.enforce-filament-mapping | Require matching filament | Refuses a print whose filament isn't mapped to a loaded slot.
            bambu.ollama.url | Ollama server | Optional. For example http://192.168.1.20:11434. Empty means no AI checks: with auto-start on, the next print then starts after you press Bed cleared.
            bambu.ollama.fallback-url | Second Ollama server | Used only when the first can't be reached. Run the same model on it.
            bambu.ollama.model | Vision model | A model picked on the AI checks page wins over this one.
            bambu.ollama.clear-confidence | How sure a clear bed must be | In percent, for the check before a print starts. Below 90, a print could start on top of a part.
            bambu.ollama.think | Let the model think | Leave unset for gemma3. Thinking models such as gemma4 need Off.
            bambu.ollama.keep-alive | Keep the model loaded | For example 1h, or -1 for always. Empty leaves it to Ollama.
            bambu.ollama.timeout | Time limit per check | Allow for loading the model.
            bambu.ollama.light-settle | Wait after switching the light on | P1 cameras adapt slowly, so don't shorten this without testing.
            bambu.ollama.two-pass-bed-check | Check a clear bed twice | A second photo must agree before a print may start. Off starts prints on one answer.
            bambu.ollama.empty-plate-check | Check for an empty plate after a print | An empty plate is recorded as Empty and the printer is held.
            bambu.ollama.failure-check-interval | Time between failure checks | For printers that are printing.
            bambu.ollama.pause-on-failure | Pause a failed print | Off only sends an alert.
            bambu.ollama.failure-confirm-delay | Wait before confirming a failure | A second photo is checked after this.
            bambu.ollama.first-layer-delay | Give up on the first-layer check after | A limit, not a wait. Long preheats need 30m.
            bambu.ollama.first-layer-max-layer | Last layer that counts as first | Later than this, the first-layer check is skipped.
            bambu.ollama.presence-check-min-layer | Look for a part from layer | Alerts if the plate looks empty during a print. 0 turns it off.
            bambu.ollama.plate-watch | Watch the start of a print on P1 printers | Alerts if no plastic lands on the plate. Never pauses, and works without Ollama. Once used, the switch under AI checks, Safety wins over this one.
            bambu.ollama.extrusion-check-layers | Layers between clog checks | 0 turns it off. It raised false alarms when it was tried.
            bambu.bed-diff.crop-left | Bed area: left edge | As a fraction of the camera picture, 0 to 1. Defaults suit a P1.
            bambu.bed-diff.crop-top | Bed area: top edge | As a fraction of the camera picture, 0 to 1.
            bambu.bed-diff.crop-right | Bed area: right edge | As a fraction of the camera picture, 0 to 1.
            bambu.bed-diff.crop-bottom | Bed area: bottom edge | As a fraction of the camera picture, 0 to 1.
            bambu.notifications.webhook-url | Webhook address | Discord, ntfy or your own. Treated as a password, because anyone who has it can post.
            bambu.notifications.webhook-format | Webhook format | Pick discord for a Discord webhook.
            bambu.notifications.base-url | This app's address | For example https://farm.example.com:8081. Adds buttons to alerts that open the right page.
            bambu.notifications.mqtt.url | MQTT broker | For example tcp://192.168.1.10:1883, for Home Assistant.
            bambu.notifications.mqtt.username | MQTT user |
            bambu.notifications.mqtt.password | MQTT password |
            bambu.notifications.mqtt.topic | MQTT topic | Events go to topic/printer/event.
            bambu.notifications.certificate-days | Certificate warning | Days before the HTTPS certificate ends that alerts start. They repeat at 7, 3 and 1 days. 0 turns them off.
            bambu.digest-cron | Daily digest schedule | A Quartz schedule such as 0 0 7 * * ?. Setting a time on the Alerts page is easier.
            bambu.etsy.client-id | API key (keystring) | From etsy.com/developers/your-apps
            bambu.etsy.shared-secret | Shared secret |
            bambu.etsy.shop-id | Shop ID | The number, not the name.
            bambu.etsy.redirect-uri | Sign-in return address | This app's address followed by /etsy-oauth-callback, as registered with Etsy. When pasting, any https address works, and empty means https://localhost/etsy-oauth-callback
            bambu.etsy.paste-sign-in | Finish sign-in by pasting | For an app without an https address. You copy the address of the last sign-in page into the app. Off lets Etsy open the app directly.
            bambu.etsy.poll-interval | Look for orders every |
            bambu.etsy.timeout | Time limit per request |
            bambu.etsy.order-url | Order link | {id} becomes the order number.
            bambu.ebay.client-id | App ID (client ID) | From developer.ebay.com/my/keys
            bambu.ebay.client-secret | Cert ID (client secret) |
            bambu.ebay.ru-name | RuName | The name eBay gives your sign-in return address, not the address itself.
            bambu.ebay.paste-sign-in | Finish sign-in by pasting | For an app without an https address. You copy the address of the last sign-in page into the app. Off lets eBay open the app directly.
            bambu.ebay.marketplace-id | Marketplace | For example EBAY_US, EBAY_GB or EBAY_AU.
            bambu.ebay.sandbox | Use eBay's test site | Real orders don't appear there.
            bambu.ebay.poll-interval | Look for orders every |
            bambu.ebay.timeout | Time limit per request |
            bambu.ebay.order-url | Order link | {id} becomes the order number.
            bambu.cloud.enabled | Connect through Bambu Cloud | Off connects to each printer on your network.
            bambu.cloud.username | Cloud user | u_ followed by your user number.
            bambu.cloud.token | Cloud access token | Bambu's tokens expire after about three months.
            bambu.cloud.url | Cloud address |
            bambu.mcp.read-token | Agent token, read only | A long random value. Empty turns the agent connection off.
            bambu.mcp.control-token | Agent token, read and control | Also allows pausing, stopping and starting prints.
            bambu.mcp.lite-token | Token for local models | Works only on /mcp-lite.
            bambu.mcp.tls-check | Certificate to watch | Host and port of the web server that has the HTTPS certificate. The Certificate page, its alerts and the health check look there.
            bambu.mcp.clock-check-url | Clock check address | The health check compares the app's clock with this site's.
            bambu.desktop.token | Desktop feed token | At least 24 characters. Empty turns the feed off.
            bambu.backup.dir | Backup folder | Empty keeps backups beside the data. Another drive also protects against losing the disk.
            bambu.backup.keep | Daily backups to keep | 0 turns the nightly backup off.
            bambu.batch-print.library | Print library folder | Changing a file or folder here doesn't move what is already in the old one.
            bambu.maintenance-file | Maintenance file | Print hours and tasks. Many of the app's other data files are kept in the same folder.
            bambu.history-file | Print history file |
            bambu.queue-file | Print queue file |
            bambu.etsy.token-file | Etsy sign-in file |
            bambu.etsy.mapping-file | Etsy listings file |
            bambu.ebay.token-file | eBay sign-in file |
            bambu.ebay.mapping-file | eBay listings file |
            quarkus.http.host | Listen on | 0.0.0.0 accepts other devices, 127.0.0.1 only this computer.
            quarkus.http.port | Port | In Docker, the web proxy expects the current port. Changing only this one cuts off the app.
            quarkus.http.limits.max-body-size | Largest upload | For example 200M. A web proxy in front has its own limit.
            quarkus.http.http2 | HTTP/2 | Leave as it is unless you have a reason to change it.
            quarkus.http.ssl-port | HTTPS port | Used only with a certificate below.
            quarkus.http.insecure-requests | Plain HTTP requests | redirect sends them to HTTPS.
            quarkus.http.ssl.certificate.files | Certificate file | PEM format.
            quarkus.http.ssl.certificate.key-files | Certificate key file | PEM format.
            quarkus.http.ssl.certificate.key-store-file | Key store file | Instead of the two PEM files.
            quarkus.http.ssl.certificate.key-store-password | Key store password |
            quarkus.log.file.enable | Write a log file |
            quarkus.log.file.path | Log file |
            quarkus.log.category."com.tfyre".level | Log detail | INFO is normal. DEBUG writes much more.
            printer:name | Name | Shown everywhere. History, print hours, queues and stock are kept under it.
            printer:model | Model |
            printer:ip | IP address | On the printer: Settings, then Network. Give it a fixed address in your router.
            printer:device-id | Serial number | On the printer or in Bambu Studio's device page.
            printer:access-code | Access code | On the printer, next to its IP address.
            printer:enabled | Use this printer | Off leaves it out completely after a restart.
            printer:use-ams | Print from the AMS | Starting choice for prints on this printer.
            printer:timelapse | Timelapse | Starting choice for prints on this printer.
            printer:bed-levelling | Bed levelling | Starting choice for prints on this printer.
            printer:flow-calibration | Flow calibration | Starting choice for prints on this printer.
            printer:vibration-calibration | Vibration calibration | Starting choice for prints on this printer.
            printer:stream.enabled | Camera | Off turns this printer's camera off in the app.
            printer:stream.live-view | Live video through the camera relay | Needed for X1 and H2 cameras. Leave off for P1 and A1.
            printer:tasmota | Smart plug address | A Tasmota plug, for example http://192.168.1.50
            printer:tasmota-channel | Smart plug outlet | Only for a power strip: 1, 2, 3 and so on.
            printer:username | Printer user | bblp on every Bambu printer.
            printer:stream.port | Camera port |
            printer:stream.url | Camera address | Empty builds it from the IP address, or from the live video address.
            printer:stream.watch-dog | Restart the camera after no picture for |
            printer:mqtt.port | Status port |
            printer:mqtt.url | Status address | Empty builds it from the IP address and port.
            printer:mqtt.report-topic | Status topic | Empty builds it from the serial number.
            printer:mqtt.request-topic | Command topic | Empty builds it from the serial number.
            printer:mqtt.full-status | Ask for a full status every |
            printer:mqtt.capture-requests | Log commands sent to this printer | For troubleshooting. Turn it off afterwards.
            printer:ftp.port | File transfer port |
            printer:ftp.url | File transfer address | Empty builds it from the IP address and port.
            printer:ftp.log-commands | Log file transfers | For troubleshooting.
            user:role | Role | admin can do everything, normal can only look.
            user:password | Password |
            user:dark-mode | Dark theme | Unset follows the app's setting.
            """;

    private static final Map<String, Text> TEXTS = new LinkedHashMap<>();
    private static final List<String> ORDER;

    static {
        TABLE.lines().forEach(line -> {
            final String[] parts = line.split(" \\|", 3);
            TEXTS.put(parts[0].strip(), new Text(parts[1].strip(), parts[2].strip()));
        });
        ORDER = new ArrayList<>(TEXTS.keySet());
    }

    private SettingsText() {
    }

    static Text of(final String key) {
        final Text text = TEXTS.get(key);
        if (text != null) {
            return text;
        }
        final String last = key.substring(key.lastIndexOf('.') + 1).replace('-', ' ');
        return new Text(last.isEmpty() ? key : Character.toUpperCase(last.charAt(0)) + last.substring(1), "");
    }

    static int position(final String key) {
        final int i = ORDER.indexOf(key);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    static List<String> keys() {
        return ORDER;
    }
}
