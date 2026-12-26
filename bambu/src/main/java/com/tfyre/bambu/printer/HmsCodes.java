package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.logging.Log;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bambu's own text for HMS alerts and print-error codes, per printer model.
 * <p>
 * 2026-11-12: an H2D failed bed leveling twice and the app only showed "HMS 0x03002600" - half the code (the
 * attr), looked up in the old xtouch print-error table, which has no H2D entries. The full code
 * (0300-2600-0001-0008) says exactly what happened ("the left nozzle touches the heating bed abnormally ...").
 * <p>
 * The text comes from the database Bambu Studio uses ({@code e.bambulab.com/query.php?lang=en&d=<device id>}).
 * A snapshot ships in {@code resources/hms/}; {@link HmsCatalogService} refreshes it into the data folder.
 */
public final class HmsCodes {

    /**
     * One active HMS alert.
     *
     * @param code     full code, 0300-2600-0001-0008
     * @param severity 1 fatal, 2 serious, 3 common, 4 info
     * @param text     Bambu's description, or empty when the database has none
     * @param url      Bambu's wiki redirect for this code, or empty for a model without a known device id
     */
    public record Hms(String code, int severity, String text, String url) {

        /** "HMS 0300-2600-0001-0008: The left nozzle touches the heating bed abnormally..." */
        public String describe() {
            return text.isBlank() ? "HMS " + code : "HMS %s: %s".formatted(code, text);
        }
    }

    record Db(String ver, Map<String, String> hms, Map<String, String> errors) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, Db> DBS = new ConcurrentHashMap<>();
    private static final Db EMPTY = new Db("", Map.of(), Map.of());

    private HmsCodes() {
    }

    /** Bambu's device id for a model - the {@code d=} of the HMS database and wiki links. */
    public static Optional<String> deviceId(final BambuConst.PrinterModel model) {
        if (model == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(switch (model) {
            case H2D -> "094";
            case P1S -> "01P";
            case P1P -> "01S";
            case X1C -> "00M";
            case X1E -> "03W";
            case A1 -> "039";
            case A1MINI -> "030";
            default -> null;
        });
    }

    /** 0300-2600-0001-0008 from the hms entry's attr and code. */
    public static String hmsCode(final long attr, final long code) {
        return "%04X-%04X-%04X-%04X".formatted((attr >> 16) & 0xFFFF, attr & 0xFFFF, (code >> 16) & 0xFFFF, code & 0xFFFF);
    }

    /** 0300-4002 for print_error 0x03004002 (the form Bambu's app and wiki use). */
    public static String errorCode(final int code) {
        return "%04X-%04X".formatted((code >> 16) & 0xFFFF, code & 0xFFFF);
    }

    public static Hms hms(final BambuConst.PrinterModel model, final long attr, final long code) {
        final String key = "%08X%08X".formatted(attr & 0xFFFFFFFFL, code & 0xFFFFFFFFL);
        final Optional<String> dev = deviceId(model);
        final String text = dev.map(d -> db(d).hms().get(key)).orElse(null);
        final String url = dev.map(d -> "https://e.bambulab.com/index.php?e=%s&d=%s&s=device_hms&lang=en".formatted(key, d))
                .orElse("");
        return new Hms(hmsCode(attr, code), (int) ((code >> 16) & 0xFFFF), text == null ? "" : text, url);
    }

    /** Bambu's text for a print_error code on this model, falling back to the old built-in table. */
    public static Optional<String> printError(final BambuConst.PrinterModel model, final int code) {
        final String key = "%08X".formatted(code);
        return deviceId(model).map(d -> db(d).errors().get(key))
                .or(() -> BambuErrors.getPrinterError(code))
                .filter(s -> !s.isBlank());
    }

    /** "Error 0300-4002: Auto Bed Leveling failed; the task has been stopped." */
    public static String describeError(final BambuConst.PrinterModel model, final int code) {
        return "%s: %s".formatted(errorCode(code), printError(model, code).orElse("unknown error"));
    }

    /**
     * The print error and the active HMS alerts together - "Error 0300-4002: Auto Bed Leveling failed... · HMS
     * 0300-2600-0001-0008: The left nozzle touches..." - or empty when the printer reports neither.
     */
    public static Optional<String> problems(final BambuPrinter p) {
        final List<String> parts = new ArrayList<>();
        if (p.getPrintError() != 0) {
            parts.add("Error " + describeError(p.getModel(), p.getPrintError()));
        }
        parts.addAll(p.getActiveHmsErrors());
        return parts.isEmpty() ? Optional.empty() : Optional.of(String.join(" · ", parts));
    }

    /**
     * HMS entries Bambu files as "serious" that are only notices, for any AMS unit (07xx) or AMS HT (18xx):
     * <ul>
     * <li>xx-2500-0002-0001 "AMS A uses printer power for drying during loading/printing ... connect a power
     * adapter" - up whenever an H2D dries during a print (2026-11-12, it put the H2D in red on the farm status
     * and raised an HMS alert mid-print)</li>
     * <li>xx-9600-0002-0002 "Environmental temperature is too low, which will affect the drying capability"</li>
     * </ul>
     */
    public static boolean isNotice(final long attr, final long code) {
        final long module = (attr >>> 24) & 0xFF;
        if (module != 0x07 && module != 0x18) {
            return false;
        }
        final long part = attr & 0xFFFF;
        final long c = code & 0xFFFFFFFFL;
        return (part == 0x2500 && c == 0x00020001L) || (part == 0x9600 && c == 0x00020002L);
    }

    /**
     * Print errors in the toolhead / motion module's "task stopped" class (0300-4xxx) that a retry will not fix:
     * homing, bed leveling, nozzle offset / presence, fans, motors, calibration. Excludes the ones that clear on
     * their own - a cancel, a hot nozzle or chamber, an open door, AMS drying, a communication timeout.
     */
    private static final java.util.Set<Integer> TRANSIENT_0300_4 = java.util.Set.of(
            0x03004001, // timed out waiting for the nozzle to cool before homing
            0x0300400C, // task was cancelled
            0x03004013, // AMS drying
            0x0300404B, // door or top cover open
            0x0300404D, // too hot - wait
            0x03004090); // command timed out (communication)

    static boolean isHardwareError(final int code) {
        return (code >>> 16) == 0x0300 && ((code >>> 12) & 0xF) == 0x4 && !TRANSIENT_0300_4.contains(code)
                || NEEDS_HANDS.contains(code) || isExtruderJam(code);
    }

    /**
     * Errors of the "paused, needs you" class (0300-8xxx) that no retry fixes. Named one by one: most of that class
     * is worth a retry (0300-8003 is spaghetti).
     * <p>
     * 2026-12-21: P1S-3 reported all of these and the jam codes below in one print, wasn't held, and its job was
     * put back on it, to jam again. It turned out to be clogged.
     */
    private static final java.util.Set<Integer> NEEDS_HANDS = java.util.Set.of(
            0x03008008, // nozzle temperature malfunction
            0x0300800B); // the cutter is stuck

    /**
     * Failed to cut the filament (8001), cutter stuck (8002) or failed to pull the filament out of the extruder
     * (8003), from any AMS (07) or AMS HT (18) unit. From the spool holder (unit FE / FF), 8003 only asks for the
     * filament to be pulled out. None of these is one AmsRetryService retries.
     */
    private static boolean isExtruderJam(final int code) {
        final int module = code >>> 24;
        final int error = code & 0xFFFF;
        final boolean spoolHolder = ((code >>> 16) & 0xFF) >= 0xFE;
        return (module == 0x07 || module == 0x18)
                && (error == 0x8001 || error == 0x8002 || error == 0x8003 && !spoolHolder);
    }

    /**
     * Filament stuck in the extruder or hotend: the errors above, failed to pull it back (8004), failed to extrude
     * (8007), timed out purging (8013), and the H2D's overloaded extrusion motor. Not a spool that feeds badly
     * ({@link AmsRetryService} retries those) or one that ran out. With the spool holder, 8007 only asks whether
     * filament is coming out.
     */
    static boolean isJam(final int code) {
        final int module = code >>> 24;
        final int error = code & 0xFFFF;
        final boolean spoolHolder = ((code >>> 16) & 0xFF) >= 0xFE;
        return isExtruderJam(code) || code == 0x0300801E
                || (module == 0x07 || module == 0x18)
                && (error == 0x8004 || error == 0x8013 || error == 0x8007 && !spoolHolder);
    }

    /** A hardware print error and when it was last reported. */
    public record SeenFault(int code, java.time.Instant at) {
    }

    /** How long before the end of a failed print a fault that has cleared since still counts as its cause. */
    static final java.time.Duration FAULT_WINDOW = java.time.Duration.ofMinutes(30);

    /** A fatal HMS alert from the toolhead / motion module (0300-xxxx, severity 1). */
    static boolean isHardwareHms(final Hms h) {
        return h.severity() == 1 && h.code().startsWith("0300-");
    }

    /**
     * Why this printer's failure needs hands rather than a retry, or empty when a retry may work: a hardware
     * print error, else a fatal toolhead / motion HMS alert.
     */
    public static Optional<String> hardwareFault(final BambuPrinter p) {
        final int code = p.getPrintError();
        if (code != 0 && isHardwareError(code)) {
            final List<String> parts = new ArrayList<>();
            parts.add(describeError(p.getModel(), code));
            p.getActiveHms().stream().map(Hms::describe).forEach(parts::add);
            return Optional.of(String.join(" · ", parts));
        }
        return p.getActiveHms().stream().filter(HmsCodes::isHardwareHms).findFirst().map(Hms::describe);
    }

    /**
     * The same for a print that ended just now, counting an error that cleared shortly before: stopping the print, or
     * a tap on the printer's screen, clears the error but not the jam.
     *
     * @param started when the print began, or null when that isn't known
     */
    static Optional<String> hardwareFault(final BambuPrinter p, final java.time.Instant started, final java.time.Instant now) {
        return hardwareFault(p).or(() -> p.getLastHardwareError()
                .filter(f -> started != null && !f.at().isBefore(started) && !f.at().isBefore(now.minus(FAULT_WINDOW)))
                .map(f -> describeError(p.getModel(), f.code())));
    }

    // ------------------------------------------------------------------------------------------------------------

    static String version(final String dev) {
        return db(dev).ver();
    }

    /** Replaces a model's database (a fresher download). */
    static void install(final String dev, final Db db) {
        DBS.put(dev, db);
    }

    private static Db db(final String dev) {
        return DBS.computeIfAbsent(dev, HmsCodes::bundled);
    }

    private static Db bundled(final String dev) {
        try (InputStream in = HmsCodes.class.getResourceAsStream("/hms/hms_%s.json".formatted(dev))) {
            return in == null ? EMPTY : parse(MAPPER.readTree(in));
        } catch (IOException | RuntimeException ex) {
            Log.warnf("HmsCodes: bundled database for %s unreadable: %s", dev, ex.getMessage());
            return EMPTY;
        }
    }

    /** Reads either the compact form ({ver, hms, error}) or Bambu's raw query.php answer. */
    static Db parse(final JsonNode root) {
        if (root.has("data")) {
            final JsonNode data = root.path("data");
            return new Db(data.path("device_hms").path("ver").asText(""),
                    rawEntries(data.path("device_hms").path("en")), rawEntries(data.path("device_error").path("en")));
        }
        return new Db(root.path("ver").asText(""), compactEntries(root.path("hms")), compactEntries(root.path("error")));
    }

    private static Map<String, String> rawEntries(final JsonNode list) {
        final Map<String, String> m = new HashMap<>();
        list.forEach(e -> {
            final String text = e.path("intro").asText("").strip();
            if (!text.isEmpty()) {
                m.put(e.path("ecode").asText("").toUpperCase(), text);
            }
        });
        return Map.copyOf(m);
    }

    private static Map<String, String> compactEntries(final JsonNode obj) {
        final Map<String, String> m = new HashMap<>();
        obj.fields().forEachRemaining(e -> m.put(e.getKey().toUpperCase(), e.getValue().asText("")));
        return Map.copyOf(m);
    }

    static ObjectMapper mapper() {
        return MAPPER;
    }

    /** The compact JSON written to the data folder. */
    static Map<String, Object> toJson(final Db db) {
        return Map.of("ver", db.ver(), "hms", db.hms(), "error", db.errors());
    }
}
