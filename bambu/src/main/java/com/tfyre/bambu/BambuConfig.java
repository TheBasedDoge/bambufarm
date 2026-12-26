package com.tfyre.bambu;

import com.tfyre.bambu.printer.BambuConst.PrinterModel;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithConverter;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 *
 * @author Francois Steyn - (fsteyn@tfyre.co.za)
 */
@ConfigMapping(prefix = "bambu")
public interface BambuConfig {

    @WithDefault("false")
    boolean useBouncyCastle();

    @WithDefault("true")
    boolean menuLeftClick();

    @WithDefault("false")
    boolean darkMode();

    @WithDefault("5000")
    int moveXy();

    @WithDefault("3000")
    int moveZ();

    @WithDefault("1s")
    Duration refreshInterval();

    @WithDefault("true")
    boolean remoteView();

    /**
     * Path to the ffmpeg binary, used by {@link com.tfyre.bambu.printer.RtspSnapshotService} to grab AI-check
     * snapshots directly from a printer's RTSPS camera stream on models (X1C, X1E, H2D) that don't push raw
     * JPEGs over the usual port-6000 mechanism. Defaults to relying on PATH.
     */
    @WithDefault("ffmpeg")
    String ffmpegPath();

    /**
     * Base RTSP URL of an internal camera relay (e.g. {@code rtsp://mediamtx:8554} for the shipped
     * {@code docker/bambu-liveview} setup) that {@link com.tfyre.bambu.printer.RtspSnapshotService} should pull
     * AI-check snapshots from - instead of connecting to the printer's RTSPS port directly - for any printer
     * with {@code stream.live-view=true} (X1C/X1E/H2D). The printer's config key (the map key under
     * {@code bambu.printers.*}) is appended as the path, e.g. {@code rtsp://mediamtx:8554/printer5}, which
     * matches the {@code PRINTER_ID} used by that printer's "liveview" bridge container.
     * <p>
     * Bambu's camera firmware only tolerates one RTSPS client at a time. If a persistent bridge (like the
     * "liveview" container) already holds that connection, a second direct connection from this app will
     * either fail or - worse - can knock the existing one offline, breaking the live view. Setting this
     * property routes AI-check snapshots through the same already-open relay instead. Leave unset to connect
     * directly to the printer (fine when nothing else is already holding a connection to it).
     */
    Optional<String> mediamtxRtspUrl();

    /**
     * The zone the farm counts its days in, such as {@code America/New_York}. Applied by {@link FarmTimeZone} before
     * the app starts; it is here so the settings page and the file check know it. Unset = the container's or computer's.
     */
    Optional<String> timeZone();

    /**
     * The mediamtx relay's control API, e.g. {@code http://mediamtx:9997} (internal Docker network only - the port
     * is not published). With it set, {@link com.tfyre.bambu.printer.CameraWatchdogService} reconnects a relayed
     * camera whose picture has frozen, the way restarting the relay does. Unset = it only alerts.
     */
    Optional<String> mediamtxApiUrl();

    /** User for {@link #mediamtxApiUrl()} (an {@code authInternalUsers} entry with the {@code api} action). */
    Optional<String> mediamtxApiUser();

    /** Password for {@link #mediamtxApiUser()}. A secret: lives in {@code data/.env} only. */
    Optional<String> mediamtxApiPass();

    /**
     * Whether the app keeps the relay's printers in step with its own, through {@link #mediamtxApiUrl()}: see
     * {@link com.tfyre.bambu.printer.CameraRelayService}. Off leaves that to the relay's own files.
     */
    @WithDefault("true")
    boolean mediamtxSync();

    /**
     * How long a printer must sit in a ready state (finished/idle/failed) before AI-gated auto-start will
     * attempt to start the next queued job on it - a small buffer so we're not racing end-of-print telemetry
     * or a person who's mid-way through clearing the bed. See {@link com.tfyre.bambu.printer.AutoStartService}.
     */
    @WithDefault("3m")
    Duration autoStartSettle();

    @WithDefault("bambu-maintenance.json")
    String maintenanceFile();

    /**
     * Optional cron for the daily digest ({@code 0 0 7 * * ?}). The scheduler reads this property directly;
     * it is surfaced here only so the app can say whether a cron schedule is active. The Notification Settings
     * page offers a time-of-day instead, which needs no restart.
     */
    Optional<String> digestCron();

    @WithDefault("bambu-history.json")
    String historyFile();

    @WithDefault("bambu-queue.json")
    String queueFile();

    /**
     * Filament cost per kg - when greater than 0, the History view shows estimated material cost per job.
     */
    @WithDefault("0")
    double costPerKg();

    @WithDefault("$")
    String currencySymbol();

    Notify notifications();

    public interface Notify {

        /**
         * Webhook URL for farm events (print finish/fail, printer errors, maintenance due).
         */
        Optional<String> webhookUrl();

        /**
         * Webhook payload format: json (full event), discord, or ntfy (plain text).
         */
        @WithDefault("json")
        String webhookFormat();

        /**
         * Externally reachable base URL of this app, e.g. {@code https://bambu.example.com:8081} - used to put
         * <b>link buttons</b> on alerts so a notification is one tap from the page that can act on it.
         * <p>
         * A Discord incoming webhook is strictly one-way: it can carry buttons, but Discord only delivers the
         * resulting interaction for application-owned webhooks, so a "Pause" button here would produce a click
         * nobody receives. <b>Link buttons are the exception</b> - style 5 emits no interaction at all, it just
         * opens a URL - which is why every button this sends is a link into the app rather than an action.
         * <p>
         * Unset means no buttons. Deliberately not derived from the request: notifications are sent from
         * background schedulers where there is no request to derive anything from, and a link to
         * {@code localhost} on your phone is worse than no link.
         */
        Optional<String> baseUrl();

        NotifyMqtt mqtt();

        /** Days before the HTTPS certificate ends that the first alert goes out and the digest names it. 0 = never. */
        @WithDefault("21")
        int certificateDays();

        public interface NotifyMqtt {

            /**
             * MQTT broker for farm events, e.g. tcp://192.168.1.10:1883
             */
            Optional<String> url();

            Optional<String> username();

            Optional<String> password();

            @WithDefault("bambufarm")
            String topic();

        }

    }

    Ollama ollama();

    public interface Ollama {

        /**
         * Base URL of the Ollama server, e.g. http://192.168.1.x:11434. When absent, all AI checks are skipped.
         */
        Optional<String> url();

        /**
         * Vision-capable model to use for AI checks, e.g. gemma3:12b, llava, moondream2.
         */
        @WithDefault("gemma3:12b")
        String model();

        /**
         * How sure the model has to be, in percent, before "the bed is clear" lets a print start. Only for the bed
         * check, the one check that can start a print. Below 90 a print could start on top of a part, so the settings
         * page asks twice; a value that can't be read counts as 90 (see {@link ClearConfidenceConverter}).
         */
        @WithDefault("90")
        @WithConverter(ClearConfidenceConverter.class)
        int clearConfidence();

        /**
         * How often to check actively-printing printers for spaghetti / failure.
         */
        @WithDefault("5m")
        Duration failureCheckInterval();

        /**
         * How long to keep waiting for the printer to report a layer number before giving up on the first-layer
         * check. This is a timeout, not a delay - the check fires as soon as the first layer is actually reported.
         * 30 minutes because an ASA print with a chamber preheat (the H2D above all) spends well over the old
         * 8 minutes in PREPARE before layer 1 exists; 22 of the H2D's checks were skipped on that deadline.
         */
        @WithDefault("30m")
        Duration firstLayerDelay();

        /**
         * Highest layer the first-layer check will still judge. If layers go by faster than the sampler can catch
         * them and the print is already past this, the check is skipped rather than judging a mid-print surface
         * against a first-layer prompt.
         */
        @WithDefault("3")
        int firstLayerMaxLayer();

        /**
         * HTTP request timeout for each Ollama inference call.
         */
        @WithDefault("60s")
        Duration timeout();

        /**
         * Sent to Ollama as {@code think} when set. Thinking models (gemma4, qwen3.5) need {@code false} here: left
         * to think, gemma4:12b took ~30 s a frame and qwen3.5 thought itself out of an answer on 10 of 86 bed
         * frames. Unset sends nothing, which is what gemma3 expects.
         */
        Optional<Boolean> think();

        /**
         * Sent to Ollama as {@code keep_alive} when set (e.g. 1h, -1 for forever). Loading gemma4:12b after another
         * model took 92 s - longer than {@link #timeout()} - so keep the vision model resident between checks.
         */
        Optional<String> keepAlive();

        /**
         * How long to wait after switching the chamber light on before grabbing the snapshot, so the camera's
         * auto-exposure has settled. P1-series chamber cameras are slow - a dim, mid-adaptation frame both
         * confuses the vision model and skews the pixel-diff backstop, so err on the generous side.
         */
        @WithDefault("10s")
        Duration lightSettle();

        /**
         * Second Ollama server, tried when the first can't be reached.
         * <p>
         * The bed gate fails closed, which is correct - but it means an Ollama that is down, rebooting or busy
         * stops the farm dispatching entirely rather than degrading. A second endpoint (a spare box, or the same
         * machine's other address) turns a total stop into a slower check.
         * <p>
         * Only used for <b>connection-level</b> failures - unreachable host, timeout. An HTTP error or an
         * unreadable answer is NOT retried elsewhere: the model replied, and asking a different one until you get
         * the answer you like is not a safety check.
         * <p>
         * Requires {@link #url()} to be set - this is a fallback, not an alternative. Run the same model here as
         * on the primary: the prompts and the confidence floor were tuned against one model's behaviour, and a
         * check that means something different depending on which box answered is not a check.
         */
        Optional<String> fallbackUrl();

        /**
         * Whether a confirmed print failure PAUSES the print, rather than only sending a notification.
         * <p>
         * Until this existed the failure check was advisory only: it logged and notified, and nothing in the app
         * ever called {@code commandControl}. A spaghetti failure at 23:33 therefore kept extruding into a nest
         * for as long as it took someone to read a phone.
         * <p>
         * <b>Pause, not stop.</b> Pausing is reversible - the heater stays on, the part stays stuck to the plate,
         * and a false positive costs one Resume click. Stopping would save more filament and free the printer,
         * but a false positive would destroy a good print with no way back, and a check that is occasionally
         * wrong must fail in the direction you can undo.
         * <p>
         * Never fires on a single verdict - see {@code failure-confirm-delay}.
         */
        @WithDefault("true")
        boolean pauseOnFailure();

        /**
         * How long to wait before re-checking a suspected failure, on a fresh snapshot, before acting on it.
         * <p>
         * The same reasoning as the two-pass bed check: the one decision that costs real money gets a second
         * look. Cheap, because it only ever runs on the rare bad path - and a genuine tangle is still there
         * seconds later, while a nozzle caught mid-travel over the part is not.
         */
        @WithDefault("12s")
        Duration failureConfirmDelay();

        /**
         * Layers a print must advance between the two frames of the "is it still extruding" check; 0 turns the
         * check off.
         * <p>
         * A clogged nozzle or a snapped filament leaves the printer happily tracing its toolpath in the air.
         * Nothing reports it: the P1 has no extruder encoder and no error is raised, so a job can "print" for
         * eight hours and finish at 100% with a centimetre of part on the plate. The only evidence is that the
         * part stopped getting taller, and that needs two frames far enough apart for the difference to be
         * unmistakable.
         * <p>
         * <b>Off by default since its first morning (2026-10-05).</b> gemma3:12b answered "no growth" on every
         * comparison it was given - three out of three, at 95-100% confidence, on a print that was fine - and
         * paused it. On these printers the BED descends as the part grows, so the top of the part stays at the
         * same place in the frame and 40 layers is about 3% of the picture: the model was describing what it saw.
         * Set a layer count to try it again (alert only, it no longer pauses); it needs a better question or a
         * better model before it is worth leaving on.
         */
        @WithDefault("0")
        int extrusionCheckLayers();

        /**
         * From which layer the "is there a part on the plate at all?" question is asked during a print (every
         * 15 minutes, on the failure check's frame). Two "empty plate" answers out of the last three raise an
         * alert. It never pauses. 0 turns it off.
         * <p>
         * <b>Why.</b> 2026-12-02: P1S-3 ran a 3-hour organizer on a clogged nozzle and laid down nothing. 38
         * failure checks called the bare plate "a print in progress" - they look for spaghetti and blobs and take
         * the part's existence for granted. Asked directly whether a part is there, the same model was right on
         * every real print it was shown and called about half the empty frames empty. A part must be tall enough
         * to see from this low camera, so not before layer 40, and not before a quarter of the print.
         */
        @WithDefault("40")
        int presenceCheckMinLayer();

        /**
         * Whether the first minutes of a print on a P1 are watched for plastic landing on the plate - see
         * PlateWatchService. Measured from the camera, no model involved, so it runs without Ollama too; it alerts and
         * never pauses. The switch on the AI checks page wins once it has been used.
         */
        @WithDefault("true")
        boolean plateWatch();

        /**
         * Whether a job that reaches FINISH is checked for a part left on the plate (the normal bed-clear check,
         * a minute after it ends). An empty plate means the print produced nothing: it is recorded as "Empty"
         * (not counted as a printed piece), the printer is held, and an order job goes back to the pool.
         */
        @WithDefault("true")
        boolean emptyPlateCheck();

        /**
         * Whether a "bed is clear" verdict must survive a SECOND, independently captured snapshot before a print
         * is allowed to start.
         * <p>
         * A single vision-model verdict is not stable on marginal beds. Observed on this farm: the same bed, with
         * the same pixel reading, was judged not-clear at 01:12 and clear at 01:16, and the "clear" one started a
         * print onto an occupied plate. Two passes turn one coin flip into two that must agree.
         * <p>
         * It only runs when the first pass wants to APPROVE and the pixel backstop hasn't already blocked, so the
         * common "bed dirty" path costs nothing. On the approve path it adds a light settle plus one inference,
         * which is a few seconds before starting a print measured in hours.
         * <p>
         * Note what this does and does not fix: it catches an <i>unstable</i> verdict, not a <i>consistent</i>
         * blind spot. A part the model reliably fails to see - a large dark ring on a dark plate is the known one -
         * will be missed by both passes. That case is what the contradiction override and the pixel backstop exist
         * for.
         */
        @WithDefault("true")
        boolean twoPassBedCheck();

    }

    BedDiff bedDiff();

    /**
     * Geometry for the deterministic bed pixel-diff backstop ({@code BedDiffService}). The crop selects the part
     * of the camera frame that actually shows the build plate; everything outside it (chamber walls, spool, AMS)
     * is noise that would dilute the measurement. Defaults suit a P1-series chamber camera looking down at the
     * plate from the front-left. Expressed as fractions of the frame so they hold at any resolution.
     */
    public interface BedDiff {

        @WithDefault("0.146")
        double cropLeft();

        @WithDefault("0.407")
        double cropTop();

        @WithDefault("0.896")
        double cropRight();

        @WithDefault("1.0")
        double cropBottom();

    }

    Optional<String> liveViewUrl();

    Dashboard dashboard();

    BatchPrint batchPrint();

    Map<String, Printer> printers();

    @WithDefault("false")
    boolean autoLogin();

    Map<String, User> users();

    Optional<List<Temperature>> preheat();

    Cloud cloud();

    Etsy etsy();

    Ebay ebay();

    Backup backup();

    Mcp mcp();

    /** The desktop status feed ({@code GET /api/desktop}) the Rainmeter skin in {@code desktop/rainmeter} polls. */
    Desktop desktop();

    public interface Desktop {

        /**
         * Read-only token for the feed, sent as {@code Authorization: Bearer <token>}. At least 24 characters;
         * unset = the feed answers 503. Its own value so a desktop PC can be cut off without touching the MCP tokens.
         */
        Optional<String> token();
    }

    /**
     * The MCP server agents use, at {@code /mcp}. Every request must carry
     * {@code Authorization: Bearer <token>}; with no token configured the endpoint answers 503 and does nothing.
     * The control token also unlocks the control tools (phase 2); the read token only the read-only ones.
     */
    public interface Mcp {

        /** Read-only access. Generate a long random value; it lives in data/.env only. */
        Optional<String> readToken();

        /** Read + control (pause/stop/bed cleared/...). Separate from the read token on purpose. */
        Optional<String> controlToken();

        /**
         * For {@code /mcp-lite} only: the small tool set for local models (Open WebUI + Ollama). Its own value so
         * it can be revoked without touching Claude's tokens; it does nothing on {@code /mcp}.
         */
        Optional<String> liteToken();

        /** host:port health_check reads the TLS certificate from - the nginx container on the compose network. */
        @WithDefault("nginx:443")
        String tlsCheck();

        /** URL whose HTTP Date header health_check compares the app clock against (report only). */
        @WithDefault("https://www.cloudflare.com/")
        String clockCheckUrl();
    }

    /** The nightly zip of the app's data files (BackupService). */
    public interface Backup {

        /**
         * Where the zips go. Unset = a {@code backups} folder beside the data files, which protects against a
         * bad write or a mistake but not against losing the disk - point this at another drive or a network
         * share for that.
         */
        Optional<String> dir();

        /** How many daily zips to keep; older ones are deleted. 0 turns the backup off. */
        @WithDefault("14")
        int keep();
    }

    public interface Ebay {

        /**
         * Where the Automation overview links an order to, so you can go straight to it and print the label.
         * {@code {id}} is replaced with the eBay order id. See {@link Etsy#orderUrl()} for why this is config.
         * <p>
         * eBay's documented entry point is the Seller Hub orders list at {@code https://www.ebay.com/sh/ord};
         * the per-order form below is the one in common use but is not documented, so treat it as a default to
         * correct rather than a guarantee.
         */
        @WithDefault("https://www.ebay.com/sh/ord/details?orderid={id}")
        String orderUrl();

        /**
         * eBay App ID (Client ID), from https://developer.ebay.com/my/keys
         */
        Optional<String> clientId();

        /**
         * eBay Cert ID (Client Secret).
         */
        Optional<String> clientSecret();

        /**
         * The "RuName" (redirect URL name) eBay assigns your app - an opaque identifier, NOT a real URL. Set the
         * actual HTTPS callback (this app's /ebay-oauth-callback) as the "Auth Accepted URL" for this RuName in
         * Your Account &gt; Application Keys &gt; User Tokens.
         */
        Optional<String> ruName();

        /**
         * Finish the sign-in by pasting the address the browser ends on, for an app without an https address of
         * its own. Off: eBay sends the browser straight back to /ebay-oauth-callback.
         */
        @WithDefault("false")
        boolean pasteSignIn();

        /**
         * Marketplace to fetch orders for, e.g. EBAY_US, EBAY_GB, EBAY_AU.
         */
        @WithDefault("EBAY_US")
        String marketplaceId();

        /**
         * Use the sandbox environment (auth.sandbox.ebay.com / api.sandbox.ebay.com) instead of production.
         */
        @WithDefault("false")
        boolean sandbox();

        /**
         * How often to poll eBay for new/updated unfulfilled orders.
         */
        @WithDefault("10m")
        Duration pollInterval();

        @WithDefault("30s")
        Duration timeout();

        @WithDefault("bambu-ebay-tokens.json")
        String tokenFile();

        @WithDefault("bambu-ebay-mappings.json")
        String mappingFile();

    }

    public interface Etsy {

        /**
         * Where the Automation overview links an order to, so you can go straight to it and print the label.
         * {@code {id}} is replaced with the receipt id.
         * <p>
         * Configurable rather than hardcoded because this is a page URL, not an API: it isn't in Etsy's developer
         * documentation, marketplaces reorganise their seller UI without notice, and a wrong link here should cost
         * a config edit rather than a rebuild. If it stops landing on the order, set it to whatever your browser
         * shows when you open one - or to the plain orders list if Etsy drops per-order URLs.
         */
        @WithDefault("https://www.etsy.com/your/orders/sold?order_id={id}")
        String orderUrl();

        /**
         * Etsy App API Key (keystring), from https://www.etsy.com/developers/your-apps
         */
        Optional<String> clientId();

        /**
         * Etsy App shared secret, used together with the keystring for the x-api-key header.
         */
        Optional<String> sharedSecret();

        /**
         * Numeric shop ID to pull receipts/listings for.
         */
        Optional<String> shopId();

        /**
         * Callback URL registered with the Etsy app, e.g. https://farm.example.com:8081/etsy-oauth-callback
         */
        Optional<String> redirectUri();

        /**
         * Finish the sign-in by pasting the address the browser ends on, for an app without an https address of
         * its own. Off: Etsy sends the browser straight back to {@link #redirectUri()}. On: that address is only a
         * name both sides agree on, nothing has to answer there, and without one
         * {@code https://localhost/etsy-oauth-callback} is used.
         */
        @WithDefault("false")
        boolean pasteSignIn();

        /**
         * How often to poll Etsy for new/updated unfulfilled orders.
         */
        @WithDefault("10m")
        Duration pollInterval();

        @WithDefault("30s")
        Duration timeout();

        @WithDefault("bambu-etsy-tokens.json")
        String tokenFile();

        @WithDefault("bambu-etsy-mappings.json")
        String mappingFile();

    }

    public interface BatchPrint {

        @WithDefault("true")
        boolean skipSameSize();

        @WithDefault("true")
        boolean timelapse();

        @WithDefault("true")
        boolean bedLevelling();

        @WithDefault("true")
        boolean flowCalibration();

        @WithDefault("true")
        boolean vibrationCalibration();

        @WithDefault("true")
        boolean enforceFilamentMapping();

        @WithDefault("bambu-library")
        String library();
        
    }

    public interface Cloud {

        @WithDefault("false")
        boolean enabled();

        @WithDefault("ssl://us.mqtt.bambulab.com:8883")
        String url();

        Optional<String> username();

        Optional<String> token();

    }

    public interface Dashboard {

        @WithDefault("true")
        boolean remoteView();

        @WithDefault("true")
        boolean filamentFullName();

    }

    public interface Printer {

        @WithDefault("true")
        boolean enabled();

        Optional<String> name();

        String deviceId();

        @WithDefault("bblp")
        String username();

        String accessCode();

        String ip();

        @WithDefault("true")
        boolean useAms();

        @WithDefault("true")
        boolean timelapse();

        @WithDefault("true")
        boolean bedLevelling();

        @WithDefault("true")
        boolean flowCalibration();

        @WithDefault("true")
        boolean vibrationCalibration();

        Mqtt mqtt();

        Ftp ftp();

        Stream stream();

        @WithDefault("unknown")
        @WithConverter(PrinterModelConverter.class)
        PrinterModel model();

        /**
         * Base URL of a Tasmota smart plug powering this printer, e.g. http://192.168.1.50
         */
        Optional<String> tasmota();

        /**
         * For multi-outlet Tasmota devices (power strips), the outlet channel number: 1, 2, 3…
         * Leave empty (default) for single-outlet plugs.
         * Config: bambu.printers.&lt;id&gt;.tasmota-channel=2
         */
        Optional<Integer> tasmotaChannel();

        public interface Mqtt {

            @WithDefault("8883")
            int port();

            Optional<String> url();

            Optional<String> reportTopic();

            Optional<String> requestTopic();

            /**
             * Diagnostic: also subscribe to this printer's <b>request</b> topic and log every print-related
             * command anyone sends it - Bambu Studio, Handy, this app. The way to see exactly what Studio puts
             * in a {@code project_file} command (its AMS filament-identity fields are undocumented and the
             * network plugin is closed) so the same can be sent from here. Off by default; one more MQTT
             * session per printer while on.
             */
            @WithDefault("false")
            boolean captureRequests();

            @WithDefault("10m")
            Duration fullStatus();

        }

        public interface Ftp {

            @WithDefault("990")
            int port();

            Optional<String> url();

            @WithDefault("false")
            boolean logCommands();

        }

        public interface Stream {

            @WithDefault("true")
            boolean enabled();

            @WithDefault("6000")
            int port();

            @WithDefault("false")
            boolean liveView();

            Optional<String> url();

            @WithDefault("5m")
            Duration watchDog();
        }
    }

    public interface User {

        String password();

        String role();

        Optional<Boolean> darkMode();

    }

    public interface Temperature {

        String name();

        int bed();

        int nozzle();
    }
}
