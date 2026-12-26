# Alerts and connections

## Alerts

Set the channel under **Settings > App settings**, then choose what is sent under **Settings > Alerts**, where **Send Test** tries it out. **Settings > Alert log** keeps the last 500 alerts and whether each was delivered.

**Discord, ntfy or your own webhook**

```properties
bambu.notifications.webhook-url=https://discord.com/api/webhooks/...
bambu.notifications.webhook-format=discord
bambu.notifications.base-url=https://farm.example.com:8081
```

The format is `discord`, `ntfy` or `json`. Discord and ntfy alerts include a camera picture where it helps. With `base-url` set, alerts link to the right page. Anyone who has the webhook address can post to it, so treat it as a password.

**MQTT, for Home Assistant**

```properties
bambu.notifications.mqtt.url=tcp://192.168.1.10:1883
bambu.notifications.mqtt.username=user
bambu.notifications.mqtt.password=password
bambu.notifications.mqtt.topic=bambufarm
```

Each alert goes to `<topic>/<printer>/<event>` as JSON:

```json
{"timestamp":"2026-06-12T21:30:00-04:00","event":"fail","printer":"P1S-2","message":"Print failed: part.3mf (2h 14m)"}
```

```yaml
trigger:
  - platform: mqtt
    topic: bambufarm/+/fail
```

| Group | Events |
|---|---|
| Prints | `finish` `fail` `stopped` `print_paused` `print_empty` `auto_start` `auto_start_blocked` `auto_requeue` |
| Printers | `error` `hms` `fault_hold` `jam_rest` `bed_waiting` `bed_check_stuck` `ams_retry` `dry_failed` `camera_down` `maintenance` `tasmota_off` |
| AI | `failure_detected` `first_layer_issue` |
| Orders | `new_order` `auto_queue` `auto_queue_skipped` `dispatch_blocked` `order_printed` `order_needs_requeue` `order_from_stock` `order_cancelled` `shipped_early` `ship_by` `shipment_late` `poll_failed` |
| System | `digest` `spool_low` `backup_failed` `login_locked` `mcp_action` `simulate_mode` |

For order events, the printer part of the topic is the marketplace.

The **daily digest** is one message with the farm's state and the last 24 hours. Set its time on the Alerts page.

## Smart plugs

Set a printer's **Smart plug address** to a Tasmota plug, such as `http://192.168.1.50`. For a power strip, also set the outlet number. The plug can then be switched from the app. Under **Settings > Smart plugs** it can also switch off after the printer has been idle with an empty queue for a while.

## Agents (MCP)

An AI agent such as Claude can read and run the farm through [MCP](https://modelcontextprotocol.io) at `/mcp`. It's off until you set a token of at least 24 characters:

```properties
bambu.mcp.read-token=...
bambu.mcp.control-token=...
```

Requests need `Authorization: Bearer <token>`.

- The **read token** shows printers, orders, history, logs and AI results.
- The **control token** can also start, pause and stop prints, move jobs and change stock. Risky actions need a confirmation, and every change sends an alert.
- `/mcp-lite`, with `bambu.mcp.lite-token`, offers six simple tools for small local models. Three of them act on the farm: start a print, mark a bed cleared, and pause a printer.

Every call is logged in `mcp-audit.jsonl` in the data folder. Access codes, tokens and passwords are removed from answers. The list of tools is in the code, under `bambu/src/main/java/com/tfyre/bambu/mcp`.

## Desktop widget

A [Rainmeter](https://www.rainmeter.net/) skin shows the farm on a Windows desktop. It reads `/api/desktop` with its own token, `bambu.desktop.token`, and can't control anything. See [its guide](../desktop/rainmeter/README.md).

## Install it as an app

Over HTTPS, phones and browsers offer to install the farm as an app or add it to the home screen.
