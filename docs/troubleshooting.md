# Troubleshooting

The app's log is `application.log` in the data folder. The Windows app also has a `logs` folder: right-click its icon and choose **Open data folder**.

## The printer shows its status but ignores commands

Newer firmware accepts commands from other apps only with **Developer Mode** on. Without it, the printer drops them silently. BambuFarm recognises this and logs `REFUSED a control command` instead of sending them.

Switch on LAN Only mode and Developer Mode on the printer. A firmware update can switch Developer Mode off again.

## The printer is offline

1. Check its IP address in the settings. Give it a fixed address in your router.
2. Check the access code. The printer makes a new one when you refresh it or reset the printer.
3. Test the connection from the computer that runs the farm:

   ```powershell
   Test-NetConnection 192.168.1.50 -Port 8883
   ```

If the ping works but the port doesn't, look at `InterfaceAlias` in the answer. If it names your VPN, the VPN is taking the route to your own network. With Tailscale, this happens when another device advertises the same subnet. Run `tailscale set --accept-routes=false` on the farm computer, or stop advertising that route.

| Port on the printer | Used for |
|---|---|
| 8883 | Status and commands |
| 990 | Files on the SD card |
| 6000 | Camera on P1 and A1 |
| 322 | Camera on X1 and H2 |

## No camera picture

- **X1 and H2:** switch on **LAN Mode Liveview** on the printer, then restart the printer. The switch alone doesn't start the camera service.
- **Docker farm:** these cameras also need the relay. Run `.\install-live.ps1 -Cameras`, again after a firmware update. See [Docker farm](docker-farm.md#x1-and-h2-cameras).
- **Picture but no live video:** port 8189 may be blocked, or the relay announces the wrong address. See the same page.

## The SD card is empty, or uploads fail

- Put a memory card in the printer. On the H2D, only the card slot can be reached, not its internal storage. Without a card, nothing can be sent to it.
- X1 and H2 printers need **SD card access for X1 and H2 printers** (`bambu.use-bouncy-castle=true`), and Java started with `-Djdk.tls.useExtendedMasterSecret=false`. The Docker installer sets both.
- "Problem parsing gcode.3mf" (5004003) usually means the file on the card is cut short. BambuFarm compares the size after each upload, so send it again from the app.

## Nothing prints although jobs are waiting

The **Automation** page says what each job is waiting for. The usual reasons:

- the bed is waiting for you: press **Bed cleared**;
- no printer has the right filament and colour loaded, or no part slice fits a free printer;
- the printer is held: press **Release hold** once it's fixed;
- auto-start is off for the printer;
- AI checks are on, but Ollama or the camera doesn't answer. Nothing starts without an answer.

If the AI calls an empty bed clear but the pixel check refuses it, the bed is probably at a height it has no photo of. Clear it by hand with **Bed cleared**. That also adds a photo of this height, if the AI agrees that the bed is empty and **Also accept empty-bed photos at other heights** is on under **AI checks > Safety**.

## Signing in shows "Cookies disabled"

The Docker farm's sign-in needs HTTPS. Open it at `https://`, not through plain HTTP.

## "Today" resets at the wrong hour

The app counts days in its own time zone, and in UTC if none is set. The log names the zone at startup. Choose yours under **Settings > App settings > General > Time zone** and restart the app.

## See what Bambu Studio sends

To compare a print started from Bambu Studio with one from BambuFarm, switch on **Log commands sent to this printer** for that printer and restart. Each command is then written to the log. Switch it off afterwards.
