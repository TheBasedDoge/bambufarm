# Automation and camera checks

## Auto-start

With auto-start on for a printer, its next job starts by itself once the bed is clear. It's off until you switch it on, per printer, on the **Automation** page. A printer must sit ready for 3 minutes first (**Wait before auto-start**).

How the app knows the bed is clear depends on whether you use AI checks:

- **Without AI checks,** you take the part off and press **Bed cleared**. The next job then starts. You get one alert per print that a bed is waiting. This is how a new install works. Order jobs in the shared pool wait until you pick a printer for them, unless you switch on **Bed Cleared Starts Orders**. Then the button starts one of those too.
- **With AI checks,** the camera decides. If the model doesn't answer, or there is no picture, nothing starts.

> [!WARNING]
> Local vision models can miss a dark part on a dark plate. That is why the pixel check below exists, and why an unattended printer is at your own risk.

## Set up AI checks

The checks run on your own [Ollama](https://ollama.com/) server. The pictures it checks aren't sent to a cloud service, but alerts to Discord or ntfy can include one.

1. On the computer that runs Ollama: `ollama pull gemma3:12b`. That computer has to be reachable from the farm.
2. Under **Settings > App settings**, set **Ollama server**, for example `http://192.168.1.20:11434`. Restart the app.
3. On the **AI checks** page, save a photo of each printer's empty bed and check the area it looks at. Take the photo after a print has finished and been removed, because that's when the real checks run.
4. Use **Measure now** with an empty bed, then with a part on it, and see that the readings differ.

Thinking models such as gemma4 need **Let the model think** set to off. You can name a second server that is used when the first can't be reached.

## What is checked

| Check | When | What it does |
|---|---|---|
| Clear bed | Before a job starts | Must say clear twice (**Check a clear bed twice**) |
| Failure | Every 5 minutes while printing | Two pictures must agree, then the print is paused. An H2D is paused only when the next check agrees too |
| First layer | Up to layer 3 | Alert |
| Part on the plate | From layer 40, every 15 minutes | Alert, never pauses |
| Empty plate | After a print finishes | Records the job as Empty and holds the printer |
| Plate watch (P1 only) | The first minutes | Measures new plastic without a model, so it also runs with AI checks off or without Ollama. Alert only |
| Clog check | Off by default | Experimental, gave false alarms. Alert only |

**The pixel check** compares the bed with saved photos of it empty, without a model. If the difference is over the limit, the bed counts as occupied, whatever the model says. The bed stops at a different height after each print, so the app keeps up to 24 empty-bed photos per printer and adds one when you press **Bed cleared** and the model agrees. A match with any of them overrules a single bad comparison.

The switches for the pixel check, the photos at other heights and plate watch are on **AI checks > Safety**, and their finer limits are under **Advanced** there. Keep **Photo match limit** at 2.5 or lower: above that, a print could start on top of a part.

The **AI checks** page has every result with its picture, the prompts, and the limits.

## Held printers

A held printer gets no new jobs until you press **Release hold**. **Bed cleared** doesn't release it. A printer is held:

- when you press **Hold**, with a reason;
- after a hardware fault that would fail the same way again, such as bed levelling, homing or a sensor;
- when a print finished with an empty plate;
- when it keeps jamming, if you switch on **Jam Rest**.

**Jam Rest**, on the Automation page, holds a printer after a number of jams within a number of days. You set both, and it starts at 3 jams in 3 days. It counts jams in the extruder or nozzle, not a spool that feeds badly or runs out, and trouble within 30 minutes counts once. The print on the printer can still be finished. The alert says why, and its **Release hold** button opens a page that puts the printer back to work. After that the count starts again. It's off until you switch it on.

## Retries

- **Auto-Requeue** gives a failed job one retry. A job for an order goes to another printer when one can take it.
- **AMS Retry** presses Retry for three AMS feeding errors that often clear by themselves, at most 3 times per error and 8 times an hour. Then the printer stays paused and you get an alert.

Both are off until you switch them on.

## Filament

Every print the app starts names the AMS slot to use. If no slot holds the material the file was sliced for, the print is refused. During a print, the slot in use is compared with the file, and a mismatch sends an alert. The H2D isn't covered by that last check.

**Skip a spool that has too little filament left**, on the **Spools** page, stops a waiting order job from starting on a spool that would run out. The job goes to a tray or printer with enough, or waits with an alert. It's off until you switch it on, and it works for spools you track there and Bambu spools the AMS can read.

## AMS drying

The flame button on an AMS 2 Pro or AMS HT starts drying, now or automatically after each print.
