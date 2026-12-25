package com.tfyre.bambu.mcp;

import com.tfyre.bambu.printer.AiModelService;
import com.tfyre.bambu.printer.AmsDryService;
import com.tfyre.bambu.printer.BambuConst;
import com.tfyre.bambu.printer.BambuPrinter;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.EbayMappingService;
import com.tfyre.bambu.printer.EtsyMappingService;
import com.tfyre.bambu.printer.Filament;
import com.tfyre.bambu.printer.FilamentColor;
import com.tfyre.bambu.printer.FilamentType;
import com.tfyre.bambu.printer.HmsCodes;
import com.tfyre.bambu.printer.MappingPart;
import com.tfyre.bambu.printer.NotificationService;
import com.tfyre.bambu.printer.PrintAiService;
import com.tfyre.bambu.printer.PrintQueueService;
import com.tfyre.bambu.printer.SpoolService;
import com.tfyre.bambu.printer.StockService;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolResponse;
import io.quarkus.logging.Log;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * Farm management for an agent: everything the dashboard's menus and settings pages do that the other tools don't
 * - printer queues, AMS trays (what's loaded, load/unload, drying, RFID), print errors and speed, the AI model and
 * switch, stock, spools and the trays a mapping prints from. Same rules as {@link ControlTools}: the control token,
 * {@code confirm=true} for anything that changes something (without it the tool says what it would do), an audit
 * line and an {@code mcp_action} notification per change, and the same service calls as the UI.
 */
@Singleton
public class ManageTools {

    /** Tool names that need the control token, for {@link ControlToolFilter}. */
    static final Set<String> NAMES = Set.of("remove_queued_job", "move_queued_job", "clear_print_error", "set_print_speed",
            "set_ams_tray", "load_filament", "unload_filament", "read_tray_rfid", "ams_dry", "set_ai_checks",
            "set_ai_model", "adjust_stock", "manage_spool", "update_mapping_part");

    /** No filament prints below this. */
    private static final int TEMP_MIN = 150;

    @Inject
    BambuPrinters printers;
    @Inject
    com.tfyre.bambu.printer.PartCatalog catalog;
    @Inject
    PrintQueueService queue;
    @Inject
    PrintAiService ai;
    @Inject
    AiModelService aiModel;
    @Inject
    StockService stock;
    @Inject
    SpoolService spools;
    @Inject
    EtsyMappingService etsyMappings;
    @Inject
    EbayMappingService ebayMappings;
    @Inject
    NotificationService notifications;
    @Inject
    McpAudit audit;

    // ---------------------------------------------------------------------------------------------------------
    // printer queues
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "printer_queue", description = """
            Each printer's own queue (jobs waiting to start on that printer, in order - separate from the dispatch \
            pool): position, file, plate, trays, grams and the order it is for. remove_queued_job and \
            move_queued_job take the file name, plus the position when the same file is queued twice.""",
            annotations = @Tool.Annotations(title = "Printer queues", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse printerQueue(@ToolArg(description = "Only this printer; omit for all", required = false) final String printer) {
        return audit.run("printer_queue", McpAudit.args("printer", printer), () -> {
            final Map<String, Object> out = new LinkedHashMap<>();
            for (final BambuPrinters.PrinterDetail d : printers.getPrintersDetail()) {
                if (printer != null && !printer.isBlank() && !d.name().equalsIgnoreCase(printer.trim())) {
                    continue;
                }
                final List<PrintQueueService.QueueEntry> q = queue.getQueue(d.name());
                final List<Map<String, Object>> rows = new ArrayList<>();
                for (int i = 0; i < q.size(); i++) {
                    rows.add(entry(i + 1, q.get(i)));
                }
                out.put(d.name(), rows);
            }
            return audit.json(out);
        });
    }

    private static Map<String, Object> entry(final int position, final PrintQueueService.QueueEntry e) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("position", position);
        m.put("file", e.command().filename());
        m.put("plate", e.command().plateId());
        m.put("trays", e.command().amsMapping().stream().map(t -> FarmTools.trayLabel(t == null ? -1 : t)).toList());
        if (e.grams() > 0) {
            m.put("grams", Math.round(e.grams()));
        }
        if (e.orderRef() != null) {
            m.put("order", e.orderRef().market() + " " + e.orderRef().orderId());
        }
        return m;
    }

    @Tool(name = "remove_queued_job", description = """
            Takes a job off a printer's own queue (printer_queue lists them). An order job goes back to the \
            dispatch pool, as the queue's bin button does; to cancel an order's job for good use remove_pool_job \
            afterwards. Without confirm=true it only says what it would remove. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Remove queued job", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse removeQueuedJob(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "Words from the job's file name") final String file,
            @ToolArg(description = "Position in that printer's queue, 1 = next - needed only when several jobs match file", required = false, defaultValue = "0") final int position,
            @ToolArg(description = "true to actually remove it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("remove_queued_job", McpAudit.args("printer", printer, "file", file, "position", position, "confirm", confirm),
                () -> control(() -> withQueueEntry(printer, file, position, (name, e) -> {
                    final String what = "remove %s (plate %d) from %s's queue%s".formatted(e.command().filename(),
                            e.command().plateId(), name, PrintQueueService.returnsToPool(e) ? " - it goes back to the dispatch pool" : "");
                    if (!confirm) {
                        return preview(what);
                    }
                    queue.removeEntry(name, e);
                    return done(name, what);
                })));
    }

    @Tool(name = "move_queued_job", description = """
            Moves a job to the front of its printer's queue, so it starts next. Without confirm=true it only says \
            what it would move. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Move queued job", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse moveQueuedJob(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "Words from the job's file name") final String file,
            @ToolArg(description = "Position in that printer's queue - needed only when several jobs match file", required = false, defaultValue = "0") final int position,
            @ToolArg(description = "true to actually move it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("move_queued_job", McpAudit.args("printer", printer, "file", file, "position", position, "confirm", confirm),
                () -> control(() -> withQueueEntry(printer, file, position, (name, e) -> {
                    final String what = "move %s to the front of %s's queue".formatted(e.command().filename(), name);
                    if (!confirm) {
                        return preview(what);
                    }
                    queue.moveToFront(name, e);
                    return done(name, what);
                })));
    }

    private ToolResponse withQueueEntry(final String printer, final String file, final int position,
            final java.util.function.BiFunction<String, PrintQueueService.QueueEntry, ToolResponse> body) {
        final Optional<BambuPrinters.PrinterDetail> d = detail(printer);
        if (d.isEmpty()) {
            return unknown(printer);
        }
        final List<PrintQueueService.QueueEntry> q = queue.getQueue(d.get().name());
        final List<Integer> hits = matching(q.stream().map(e -> e.command().filename()).toList(), file, position);
        if (hits.size() != 1) {
            final List<String> all = new ArrayList<>();
            for (int i = 0; i < q.size(); i++) {
                all.add("%d. %s".formatted(i + 1, q.get(i).command().filename()));
            }
            return ToolResponse.error("%s on %s's queue matches '%s'%s - %s".formatted(hits.isEmpty() ? "nothing" : hits.size() + " jobs",
                    d.get().name(), file, position > 0 ? " at position " + position : hits.isEmpty() ? "" : "; pass the position",
                    all.isEmpty() ? "it is empty" : "it has " + String.join(" | ", all)));
        }
        return body.apply(d.get().name(), q.get(hits.get(0)));
    }

    /**
     * Which queued files (0-based) have every word of {@code file}, at {@code position} (1-based) when one is given.
     * The name is always checked: the queue can move between listing it and acting, and a place alone would then be
     * another job.
     */
    static List<Integer> matching(final List<String> queued, final String file, final int position) {
        final List<Integer> out = new ArrayList<>();
        final String want = PrintTools.norm(file);
        if (want.isEmpty()) {
            return out;
        }
        for (int i = 0; i < queued.size(); i++) {
            final String hay = PrintTools.norm(queued.get(i));
            if ((position <= 0 || position == i + 1) && java.util.Arrays.stream(want.split(" ")).allMatch(hay::contains)) {
                out.add(i);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------------------
    // printer
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "clear_print_error", description = """
            Clears the print error a printer is showing (e.g. H2D 0500-4002 after a failed start), as the \
            dashboard's Clear Print Error does, so it can take the next job. Doesn't fix the cause. Without \
            confirm=true it only shows the error it would clear. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Clear print error", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse clearPrintError(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "true to actually clear it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("clear_print_error", McpAudit.args("printer", printer, "confirm", confirm), () -> control(() -> {
            final Optional<BambuPrinter> p = printer(printer);
            if (p.isEmpty()) {
                return unknown(printer);
            }
            final BambuPrinter pr = p.get();
            if (pr.getPrintError() == 0) {
                return ToolResponse.error("%s shows no print error%s".formatted(pr.getName(), pr.getActiveHmsErrors().isEmpty() ? ""
                        : " - only HMS alerts, which clear on the printer: " + String.join(" · ", pr.getActiveHmsErrors())));
            }
            final String what = "clear the print error on %s - %s".formatted(pr.getName(),
                    HmsCodes.describeError(pr.getModel(), pr.getPrintError()));
            if (!confirm) {
                return preview(what);
            }
            p.get().commandClearPrinterError();
            p.get().commandFullStatus(true);
            return done(p.get().getName(), what);
        }));
    }

    @Tool(name = "set_print_speed", description = """
            Sets the speed of a running print: silent, normal, sport or ludicrous (the dashboard's speed menu). \
            Without confirm=true it only says what it would set. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Set print speed", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse setPrintSpeed(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "silent, normal, sport or ludicrous") final String speed,
            @ToolArg(description = "true to actually set it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("set_print_speed", McpAudit.args("printer", printer, "speed", speed, "confirm", confirm), () -> control(() -> {
            final Optional<BambuPrinter> p = printer(printer);
            if (p.isEmpty()) {
                return unknown(printer);
            }
            final BambuConst.Speed s = speed == null ? null : switch (speed.trim().toLowerCase(Locale.ROOT)) {
                case "silent", "quiet" -> BambuConst.Speed.SILENT;
                case "normal", "standard" -> BambuConst.Speed.NORMAL;
                case "sport" -> BambuConst.Speed.SPORT;
                case "ludicrous" -> BambuConst.Speed.LUDICROUS;
                default -> null;
            };
            if (s == null) {
                return ToolResponse.error("speed must be silent, normal, sport or ludicrous");
            }
            if (!p.get().getGCodeState().isPrinting()) {
                return ToolResponse.error("%s is not printing (%s)".formatted(p.get().getName(), p.get().getGCodeState()));
            }
            final String what = "set %s to %s speed".formatted(p.get().getName(), s.name().toLowerCase(Locale.ROOT));
            if (!confirm) {
                return preview(what);
            }
            p.get().commandSpeed(s);
            return done(p.get().getName(), what);
        }));
    }

    // ---------------------------------------------------------------------------------------------------------
    // AMS
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "set_ams_tray", description = """
            Sets what a tray holds - filament, colour and nozzle temperatures - on the printer itself, as the \
            dashboard's tray Configure dialog does. Use it after swapping a spool that has no RFID tag, so the \
            dispatcher and the slicer see the right material. filament: a type (ASA, PETG, PLA, HIPS, TPU...), a \
            name (Bambu PETG HF, PolyLite ASA) or a code (GFB98). colour: a hex like #161616 or a name (Black, \
            Grey, White, Red...); omitted keeps the tray's colour. Temperatures default to the filament type's usual \
            nozzle range (ASA 240-270, PETG 220-260, PLA 190-230...). Without confirm=true it only says what it \
            would set. Only on an idle printer. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Set AMS tray", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse setAmsTray(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "Tray: A1-D4, HT1-HT8 or Ext") final String tray,
            @ToolArg(description = "Filament type, name or code, e.g. ASA, 'Bambu PETG HF', GFB98") final String filament,
            @ToolArg(description = "Colour: #RRGGBB or a name like Black; omit to keep the current colour", required = false) final String colour,
            @ToolArg(description = "Minimum nozzle temperature °C (optional)", required = false, defaultValue = "0") final int minTemp,
            @ToolArg(description = "Maximum nozzle temperature °C (optional)", required = false, defaultValue = "0") final int maxTemp,
            @ToolArg(description = "true to actually set it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("set_ams_tray", McpAudit.args("printer", printer, "tray", tray, "filament", filament, "colour", colour,
                "minTemp", minTemp, "maxTemp", maxTemp, "confirm", confirm), () -> control(() -> {
                    final Optional<BambuPrinter> p = printer(printer);
                    if (p.isEmpty()) {
                        return unknown(printer);
                    }
                    final Optional<Integer> slot = tray == null ? Optional.empty() : PrintTools.parseTray(tray);
                    if (slot.isEmpty()) {
                        return ToolResponse.error("tray must be A1-D4, HT1-HT8 or Ext");
                    }
                    final Optional<Filament> f = resolveFilament(filament);
                    if (f.isEmpty()) {
                        return ToolResponse.error("unknown filament '%s' - use a type like ASA or PETG, or a name like 'Bambu PETG HF'"
                                .formatted(filament));
                    }
                    final int key = PrintTools.telemetryKey(slot.get());
                    final String nowType = p.get().getAmsTrayTypes().getOrDefault(key, "");
                    final String nowColour = p.get().getAmsTrayColors().getOrDefault(key, "");
                    final Optional<String> hex = colour == null || colour.isBlank()
                            ? (nowColour.length() >= 6 ? Optional.of(nowColour.substring(0, 6).toUpperCase(Locale.ROOT) + "FF") : Optional.empty())
                            : trayColour(colour);
                    if (hex.isEmpty()) {
                        return ToolResponse.error(colour == null || colour.isBlank()
                                ? "the tray has no colour yet - give one (#RRGGBB or a name like Black)"
                                : "colour '%s' is not #RRGGBB or a known name (%s)".formatted(colour, colourNames()));
                    }
                    final int[] temps = temps(f.get().getType(), minTemp, maxTemp);
                    if (temps[0] < TEMP_MIN || temps[1] > BambuConst.TEMPERATURE_MAX_NOZZLE || temps[0] > temps[1]) {
                        return ToolResponse.error("nozzle temperatures %d-%d °C make no sense - between %d and %d, minimum first"
                                .formatted(temps[0], temps[1], TEMP_MIN, BambuConst.TEMPERATURE_MAX_NOZZLE));
                    }
                    final Optional<ToolResponse> busy = idleOnly(p.get());
                    if (busy.isPresent()) {
                        return busy.get();
                    }
                    final int[] at = amsAndTray(slot.get());
                    final String what = "set %s %s to %s %s, %d-%d °C (was %s%s)".formatted(p.get().getName(),
                            FarmTools.trayLabel(slot.get()), f.get().getDescription(), "#" + hex.get().substring(0, 6),
                            temps[0], temps[1], nowType.isBlank() ? "empty" : nowType,
                            nowColour.isBlank() ? "" : " #" + nowColour.substring(0, Math.min(6, nowColour.length())));
                    if (!confirm) {
                        return preview(what);
                    }
                    p.get().commandFilamentSetting(at[0], at[1], f.get(), hex.get(), temps[0], temps[1]);
                    p.get().commandFullStatus(true);
                    return done(p.get().getName(), what);
                }));
    }

    @Tool(name = "load_filament", description = """
            Loads the filament from a tray into the toolhead (the tray menu's Load). Only on an idle printer. Not \
            for the AMS HT - use the printer's screen for that. Without confirm=true it only says what it would \
            load. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Load filament", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse loadFilament(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "Tray: A1-D4") final String tray,
            @ToolArg(description = "true to actually load it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("load_filament", McpAudit.args("printer", printer, "tray", tray, "confirm", confirm), () -> control(() -> {
            final Optional<BambuPrinter> p = printer(printer);
            if (p.isEmpty()) {
                return unknown(printer);
            }
            final Optional<Integer> slot = tray == null ? Optional.empty() : PrintTools.parseTray(tray);
            if (slot.isEmpty() || slot.get() > 15) {
                return ToolResponse.error("tray must be an AMS tray A1-D4");
            }
            final Optional<ToolResponse> busy = idleOnly(p.get());
            if (busy.isPresent()) {
                return busy.get();
            }
            final String what = "load %s %s (%s)".formatted(p.get().getName(), FarmTools.trayLabel(slot.get()),
                    p.get().getAmsTrayTypes().getOrDefault(slot.get(), "unknown filament"));
            if (!confirm) {
                return preview(what);
            }
            p.get().commandFilamentLoad(slot.get());
            return done(p.get().getName(), what);
        }));
    }

    @Tool(name = "unload_filament", description = """
            Unloads the filament from the toolhead back to its tray (the tray menu's Unload). Only on an idle \
            printer. Without confirm=true it only says what it would do. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Unload filament", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse unloadFilament(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "true to actually unload", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("unload_filament", McpAudit.args("printer", printer, "confirm", confirm), () -> control(() -> {
            final Optional<BambuPrinter> p = printer(printer);
            if (p.isEmpty()) {
                return unknown(printer);
            }
            final Optional<ToolResponse> busy = idleOnly(p.get());
            if (busy.isPresent()) {
                return busy.get();
            }
            final String what = "unload the filament on " + p.get().getName();
            if (!confirm) {
                return preview(what);
            }
            p.get().commandFilamentUnload();
            return done(p.get().getName(), what);
        }));
    }

    @Tool(name = "read_tray_rfid", description = """
            Asks the printer to re-read a tray's RFID tag - after a spool swap, when the tray still reports the old \
            filament. The AMS turns the spool to find the tag, so only on an idle printer. No confirm needed. Needs \
            the control token.""",
            annotations = @Tool.Annotations(title = "Re-read tray RFID", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse readTrayRfid(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "Tray: A1-D4 or HT1-HT8") final String tray) {
        return audit.run("read_tray_rfid", McpAudit.args("printer", printer, "tray", tray), () -> control(() -> {
            final Optional<BambuPrinter> p = printer(printer);
            if (p.isEmpty()) {
                return unknown(printer);
            }
            final Optional<Integer> slot = tray == null ? Optional.empty() : PrintTools.parseTray(tray);
            if (slot.isEmpty() || slot.get() == BambuConst.AMS_TRAY_VIRTUAL) {
                return ToolResponse.error("tray must be A1-D4 or HT1-HT8");
            }
            final Optional<ToolResponse> busy = idleOnly(p.get());
            if (busy.isPresent()) {
                return busy.get();
            }
            final int[] at = amsAndTray(slot.get());
            p.get().commandAmsReadRfid(at[0], at[1]);
            return ToolResponse.success("Asked %s to re-read %s's RFID tag; farm_status shows the result in a few seconds."
                    .formatted(p.get().getName(), FarmTools.trayLabel(slot.get())));
        }));
    }

    @Tool(name = "ams_dry", description = """
            Starts or stops filament drying on an AMS that can dry (AMS HT, AMS 2 Pro). ams: A-D or HT1. Without \
            a filament the tray's loaded type is used; temp minimum 45 °C. stop=true stops a running cycle. \
            Without confirm=true it only says what it would do. Needs the control token.""",
            annotations = @Tool.Annotations(title = "AMS drying", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse amsDry(
            @ToolArg(description = "Printer name") final String printer,
            @ToolArg(description = "AMS unit: A, B, C, D or HT1") final String ams,
            @ToolArg(description = "Drying temperature °C (default 55)", required = false, defaultValue = "55") final int temp,
            @ToolArg(description = "Hours (default 8)", required = false, defaultValue = "8") final int hours,
            @ToolArg(description = "Filament type, e.g. ASA; default the loaded one", required = false) final String filament,
            @ToolArg(description = "true to stop drying instead", required = false, defaultValue = "false") final boolean stop,
            @ToolArg(description = "true to actually do it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("ams_dry", McpAudit.args("printer", printer, "ams", ams, "temp", temp, "hours", hours,
                "filament", filament, "stop", stop, "confirm", confirm), () -> control(() -> {
                    final Optional<BambuPrinter> p = printer(printer);
                    if (p.isEmpty()) {
                        return unknown(printer);
                    }
                    final Optional<Integer> amsId = amsId(ams);
                    if (amsId.isEmpty()) {
                        return ToolResponse.error("ams must be A, B, C, D or HT1-HT8");
                    }
                    if (!AmsDryService.canDry(p.get(), amsId.get())) {
                        return ToolResponse.error("%s's AMS %s can't dry filament".formatted(p.get().getName(), ams.trim().toUpperCase(Locale.ROOT)));
                    }
                    if (stop) {
                        final String what = "stop drying on %s AMS %s".formatted(p.get().getName(), ams.trim().toUpperCase(Locale.ROOT));
                        if (!confirm) {
                            return preview(what);
                        }
                        p.get().commandAmsStopDry(amsId.get());
                        return done(p.get().getName(), what);
                    }
                    final String type = filament == null || filament.isBlank() ? AmsDryService.loadedFilament(p.get(), amsId.get()) : filament;
                    if (type == null || type.isBlank()) {
                        return ToolResponse.error("no filament type known for that AMS - pass filament");
                    }
                    if (hours < 1 || hours > 24) {
                        return ToolResponse.error("hours must be 1-24");
                    }
                    final String what = "dry %s on %s AMS %s at %d °C for %d h".formatted(type, p.get().getName(),
                            ams.trim().toUpperCase(Locale.ROOT), Math.max(45, temp), hours);
                    if (!confirm) {
                        return preview(what);
                    }
                    p.get().commandAmsDry(amsId.get(), type, temp, hours);
                    return done(p.get().getName(), what);
                }));
    }

    // ---------------------------------------------------------------------------------------------------------
    // AI
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "set_ai_checks", description = """
            Switches all AI camera checks on or off (the AI settings page's switch). Off means bed checks can't \
            pass, so auto-start and the dispatcher hold every bed. Without confirm=true it only says what it would \
            do. Needs the control token.""",
            annotations = @Tool.Annotations(title = "AI checks on/off", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse setAiChecks(
            @ToolArg(description = "true = on, false = off") final boolean enabled,
            @ToolArg(description = "true to actually switch", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("set_ai_checks", McpAudit.args("enabled", enabled, "confirm", confirm), () -> control(() -> {
            final String what = "switch AI checks " + (enabled ? "on" : "off") + " (now " + (ai.isRuntimeEnabled() ? "on" : "off") + ")";
            if (!confirm) {
                return preview(what);
            }
            ai.setRuntimeEnabled(enabled);
            return done(null, what);
        }));
    }

    @Tool(name = "set_ai_model", description = """
            Chooses the Ollama vision model the AI checks use (the AI settings Model tab), and its thinking mode: \
            auto (off for models that can think), off or on. model=default goes back to the config file's model. \
            Score a model with the Model tab's test bench before switching. Without confirm=true it only says what \
            it would do. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Set AI model", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse setAiModel(
            @ToolArg(description = "Model name as Ollama lists it, e.g. gemma4:12b, or 'default'") final String model,
            @ToolArg(description = "auto (default), off or on", required = false, defaultValue = "auto") final String thinking,
            @ToolArg(description = "true to actually switch", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("set_ai_model", McpAudit.args("model", model, "thinking", thinking, "confirm", confirm), () -> control(() -> {
            final AiModelService.Think think;
            try {
                think = AiModelService.Think.valueOf((thinking == null || thinking.isBlank() ? "auto" : thinking.trim()).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return ToolResponse.error("thinking must be auto, off or on");
            }
            final String m = model == null || model.isBlank() || "default".equalsIgnoreCase(model.trim()) ? null : model.trim();
            final String what = "use %s (thinking %s) for the AI checks - now %s".formatted(m == null ? "the config file's model" : m,
                    think.name().toLowerCase(Locale.ROOT), aiModel.model());
            if (!confirm) {
                return preview(what);
            }
            try {
                aiModel.choose(m, think);
            } catch (Exception ex) {
                return ToolResponse.error("not switched: " + ex.getMessage());
            }
            return done(null, what);
        }));
    }

    // ---------------------------------------------------------------------------------------------------------
    // stock and spools
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "stock", description = """
            Printed parts on the shelf (the Shelf page): per part key the file, plate, material, colour and count. \
            With query it also lists mapped parts with none on the shelf. Part keys are what adjust_stock takes.""",
            annotations = @Tool.Annotations(title = "Stock", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse stockList(@ToolArg(description = "Text to match in the file name", required = false) final String query) {
        return audit.run("stock", McpAudit.args("query", query), () -> {
            final List<Map<String, Object>> rows = new ArrayList<>();
            final Map<String, Integer> all = new TreeMap<>(stock.entries());
            if (query != null && !query.isBlank()) {
                mappedKeys().forEach(k -> all.putIfAbsent(k, 0));
            }
            all.forEach((key, count) -> {
                final StockService.PartId id = StockService.describe(key);
                if (query != null && !query.isBlank() && !String.valueOf(id.file()).toLowerCase(Locale.ROOT)
                        .contains(query.trim().toLowerCase(Locale.ROOT))) {
                    return;
                }
                final Map<String, Object> m = new LinkedHashMap<>();
                m.put("partKey", key);
                m.put("file", id.file());
                m.put("plate", id.plateId());
                if (id.material() != null) {
                    m.put("material", id.material());
                }
                if (id.color() != null) {
                    m.put("colour", id.color());
                }
                m.put("count", count);
                rows.add(m);
            });
            return audit.json(Map.of("parts", rows));
        });
    }

    /** The stock key of every part a listing prints. */
    private Set<String> mappedKeys() {
        final Set<String> out = new java.util.HashSet<>();
        etsyMappings.entries().values().forEach(e -> e.parts().forEach(p -> out.add(StockService.partKey(p))));
        ebayMappings.entries().values().forEach(e -> e.parts().forEach(p -> out.add(StockService.partKey(p))));
        return out;
    }

    @Tool(name = "adjust_stock", description = """
            Changes a shelf count by delta (+ to add pieces, - to take them), with a reason for the ledger - e.g. \
            after counting the shelf, or a piece found broken. Without confirm=true it only says what it would do. \
            Needs the control token.""",
            annotations = @Tool.Annotations(title = "Adjust stock", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse adjustStock(
            @ToolArg(description = "Part key from the stock tool") final String partKey,
            @ToolArg(description = "Pieces to add (positive) or remove (negative)") final int delta,
            @ToolArg(description = "Why, for the ledger") final String reason,
            @ToolArg(description = "true to actually change it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("adjust_stock", McpAudit.args("partKey", partKey, "delta", delta, "reason", reason, "confirm", confirm),
                () -> control(() -> {
                    if (partKey == null || partKey.isBlank() || delta == 0) {
                        return ToolResponse.error("give a part key and a non-zero delta");
                    }
                    if (!stock.entries().containsKey(partKey) && !mappedKeys().contains(partKey)) {
                        return ToolResponse.error("no part has the key '%s' - copy it from the stock tool (pass query to list parts with none on the shelf)"
                                .formatted(partKey));
                    }
                    final int now = stock.get(partKey);
                    final String what = "change %s from %d to %d (%s)".formatted(StockService.describe(partKey).file(), now,
                            Math.max(0, now + delta), reason == null || reason.isBlank() ? "no reason given" : reason);
                    if (!confirm) {
                        return preview(what);
                    }
                    stock.adjust(partKey, delta, "agent: " + (reason == null ? "" : reason));
                    return done(null, "stock: " + what);
                }));
    }

    @Tool(name = "spools", description = """
            Tracked spools (the Filament Spools page): id, name, material, colour, grams left, low threshold, and \
            which printer tray each is loaded in.""",
            annotations = @Tool.Annotations(title = "Spools", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse spoolList() {
        return audit.run("spools", Map.of(), () -> {
            final Map<String, String> where = new LinkedHashMap<>();
            for (final BambuPrinters.PrinterDetail d : printers.getPrintersDetail()) {
                for (final Integer key : d.printer().getAmsTrayTypes().keySet()) {
                    spools.getAssignedSpoolId(d.name(), key).ifPresent(id -> where.put(id, d.name() + " " + FarmTools.trayLabel(key)));
                }
            }
            final List<Map<String, Object>> rows = new ArrayList<>();
            for (final SpoolService.Spool s : spools.getSpools()) {
                final Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", s.id());
                m.put("name", s.name());
                m.put("material", s.material());
                m.put("colour", s.color());
                m.put("gramsLeft", Math.round(s.remainingGrams()));
                m.put("gramsTotal", Math.round(s.totalGrams()));
                m.put("lowAt", Math.round(s.lowThresholdGrams()));
                m.put("loadedIn", where.getOrDefault(s.id(), "-"));
                rows.add(m);
            }
            return audit.json(Map.of("spools", rows));
        });
    }

    @Tool(name = "manage_spool", description = """
            Adds, edits, refills, deletes or assigns a tracked spool. action: add (name, material, colour, grams, \
            lowAt), update (id plus any field to change, gramsLeft too), refill (id - a fresh spool of the same \
            kind), delete (id), assign (id, printer, tray - id 'none' unassigns the tray). Without confirm=true it \
            only says what it would do. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Manage spool", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, openWorldHint = false))
    ToolResponse manageSpool(
            @ToolArg(description = "add, update, refill, delete or assign") final String action,
            @ToolArg(description = "Spool id (from spools); 'none' with assign clears the tray", required = false) final String id,
            @ToolArg(description = "Name", required = false) final String name,
            @ToolArg(description = "Material, e.g. ASA", required = false) final String material,
            @ToolArg(description = "Colour", required = false) final String colour,
            @ToolArg(description = "Total grams (add/update)", required = false, defaultValue = "0") final double grams,
            @ToolArg(description = "Grams left (update)", required = false, defaultValue = "-1") final double gramsLeft,
            @ToolArg(description = "Low-spool warning threshold in grams", required = false, defaultValue = "-1") final double lowAt,
            @ToolArg(description = "Printer (assign)", required = false) final String printer,
            @ToolArg(description = "Tray (assign): A1-D4, HT1 or Ext", required = false) final String tray,
            @ToolArg(description = "true to actually do it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("manage_spool", McpAudit.args("action", action, "id", id, "name", name, "material", material,
                "colour", colour, "grams", grams, "gramsLeft", gramsLeft, "lowAt", lowAt, "printer", printer, "tray", tray,
                "confirm", confirm), () -> control(() -> {
                    final String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
                    final Optional<SpoolService.Spool> s = id == null ? Optional.empty() : spools.getSpool(id.trim());
                    switch (a) {
                        case "add" -> {
                            if (name == null || name.isBlank() || material == null || material.isBlank() || grams <= 0) {
                                return ToolResponse.error("add needs name, material and grams");
                            }
                            final String what = "add spool %s (%s %s, %.0f g)".formatted(name, material, colour == null ? "" : colour, grams);
                            if (!confirm) {
                                return preview(what);
                            }
                            final String newId = spools.addSpool(name.trim(), material.trim(), colour == null ? "" : colour.trim(), grams,
                                    lowAt >= 0 ? lowAt : 100);
                            return done(null, what + " - id " + newId);
                        }
                        case "update" -> {
                            if (s.isEmpty()) {
                                return ToolResponse.error("no spool with id " + id);
                            }
                            final SpoolService.Spool o = s.get();
                            final double total = grams > 0 ? grams : o.totalGrams();
                            final SpoolService.Spool n = new SpoolService.Spool(o.id(), pick(name, o.name()), pick(material, o.material()),
                                    pick(colour, o.color()), total, gramsLeft >= 0 ? gramsLeft : o.remainingGrams(),
                                    lowAt >= 0 ? lowAt : o.lowThresholdGrams());
                            final String what = "update spool %s: %s".formatted(o.name(), n);
                            if (!confirm) {
                                return preview(what);
                            }
                            spools.updateSpool(o.id(), n.name(), n.material(), n.color(), n.totalGrams(), n.remainingGrams(), n.lowThresholdGrams());
                            return done(null, "updated spool " + n.name());
                        }
                        case "refill", "delete" -> {
                            if (s.isEmpty()) {
                                return ToolResponse.error("no spool with id " + id);
                            }
                            final String what = "%s spool %s".formatted(a, s.get().name());
                            if (!confirm) {
                                return preview(what);
                            }
                            if (a.equals("refill")) {
                                spools.refill(s.get().id());
                            } else {
                                spools.deleteSpool(s.get().id());
                            }
                            return done(null, what);
                        }
                        case "assign" -> {
                            final Optional<BambuPrinter> p = printer(printer);
                            if (p.isEmpty()) {
                                return unknown(printer);
                            }
                            final Optional<Integer> slot = tray == null ? Optional.empty() : PrintTools.parseTray(tray);
                            if (slot.isEmpty()) {
                                return ToolResponse.error("tray must be A1-D4, HT1-HT8 or Ext");
                            }
                            final boolean clear = id == null || id.isBlank() || "none".equalsIgnoreCase(id.trim());
                            if (!clear && s.isEmpty()) {
                                return ToolResponse.error("no spool with id " + id);
                            }
                            final String what = clear ? "clear the spool on %s %s".formatted(p.get().getName(), FarmTools.trayLabel(slot.get()))
                                    : "put spool %s on %s %s".formatted(s.get().name(), p.get().getName(), FarmTools.trayLabel(slot.get()));
                            if (!confirm) {
                                return preview(what);
                            }
                            spools.assign(p.get().getName(), PrintTools.telemetryKey(slot.get()), clear ? null : s.get().id());
                            return done(p.get().getName(), what);
                        }
                        default -> {
                            return ToolResponse.error("action must be add, update, refill, delete or assign");
                        }
                    }
                }));
    }

    // ---------------------------------------------------------------------------------------------------------
    // mappings
    // ---------------------------------------------------------------------------------------------------------

    @Tool(name = "update_mapping_part", description = """
            Changes how one mapped part prints (the Mappings page's part row): its trays (first filament, then the \
            others - e.g. 'A2,HT1' for ASA with HIPS supports in the AMS HT), filament type, colour, copies per \
            unit and plate. Find the listing, variation and file with the mappings tool; variation can be omitted \
            when the listing has one mapping. Only fields you pass change; tray 'none' clears the trays. Without \
            confirm=true it only shows the before and after. Needs the control token.""",
            annotations = @Tool.Annotations(title = "Update mapping part", readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    ToolResponse updateMappingPart(
            @ToolArg(description = "etsy or ebay") final String market,
            @ToolArg(description = "Listing id (or eBay listing key) as mappings shows it") final String listing,
            @ToolArg(description = "Variation text as mappings shows it; omit or '(all)' for the whole listing", required = false) final String variation,
            @ToolArg(description = "Text in the part's file name, e.g. SideWalls") final String file,
            @ToolArg(description = "Trays, comma-separated in filament order, e.g. A2 or A2,HT1; 'none' clears", required = false) final String trays,
            @ToolArg(description = "Filament type the part must print in, e.g. ASA; 'any' clears", required = false) final String filament,
            @ToolArg(description = "Colour name the part must print in (Black, Grey...); 'any' clears", required = false) final String colour,
            @ToolArg(description = "Copies per unit ordered (0 = unchanged)", required = false, defaultValue = "0") final int copies,
            @ToolArg(description = "Plate (0 = unchanged)", required = false, defaultValue = "0") final int plate,
            @ToolArg(description = "true to actually save it", required = false, defaultValue = "false") final boolean confirm) {
        return audit.run("update_mapping_part", McpAudit.args("market", market, "listing", listing, "variation", variation,
                "file", file, "trays", trays, "filament", filament, "colour", colour, "copies", copies, "plate", plate,
                "confirm", confirm), () -> control(() -> {
                    final boolean etsy = "etsy".equalsIgnoreCase(market == null ? "" : market.trim());
                    if (!etsy && !"ebay".equalsIgnoreCase(market == null ? "" : market.trim())) {
                        return ToolResponse.error("market must be etsy or ebay");
                    }
                    // With the catalog's slices, as the Mappings page's editor has them: saving a part writes the slices it
                    // carries back to the catalog, so one saved without them would lose its H2D file.
                    final Map<String, List<MappingPart>> raw = new LinkedHashMap<>();
                    if (etsy) {
                        etsyMappings.entries().forEach((k, v) -> raw.put(k, v.parts()));
                    } else {
                        ebayMappings.entries().forEach((k, v) -> raw.put(k, v.parts()));
                    }
                    final String l = listing == null ? "" : listing.trim();
                    final String v = variation == null || variation.isBlank() || "(all)".equals(variation.trim()) ? null : variation.trim();
                    final List<String> keys = raw.keySet().stream().filter(k -> (k.contains("|") ? k.substring(0, k.indexOf('|')) : k).equals(l))
                            .filter(k -> v == null ? true : k.contains("|") && k.substring(k.indexOf('|') + 1).equalsIgnoreCase(v))
                            .toList();
                    if (keys.isEmpty()) {
                        return ToolResponse.error("no %s mapping for listing %s%s".formatted(market, l, v == null ? "" : " / " + v));
                    }
                    if (keys.size() > 1) {
                        return ToolResponse.error("listing %s has %d mappings - pass variation, one of: %s".formatted(l, keys.size(),
                                String.join(" | ", keys.stream().map(k -> k.contains("|") ? k.substring(k.indexOf('|') + 1) : "(all)").toList())));
                    }
                    final String key = keys.get(0);
                    final List<MappingPart> parts = new ArrayList<>(raw.get(key) == null ? List.of() : raw.get(key));
                    final String f = file == null ? "" : PrintTools.norm(file);
                    final List<Integer> idx = new ArrayList<>();
                    for (int i = 0; i < parts.size(); i++) {
                        final MappingPart p = parts.get(i);
                        final String hay = PrintTools.norm(p.path() + " " + String.join(" ", p.variants().values()));
                        if (!f.isBlank() && hay.contains(f)) {
                            idx.add(i);
                        }
                    }
                    if (idx.size() != 1) {
                        return ToolResponse.error("%d parts of that mapping match '%s': %s".formatted(idx.size(), file,
                                String.join(" | ", OrderTools.parts(parts))));
                    }
                    final MappingPart o = parts.get(idx.get(0));
                    Integer slot = o.amsSlot();
                    List<Integer> extra = o.extraSlots();
                    if (trays != null && !trays.isBlank()) {
                        if ("none".equalsIgnoreCase(trays.trim())) {
                            slot = null;
                            extra = List.of();
                        } else {
                            final Optional<List<Integer>> parsed = parseTrays(trays);
                            if (parsed.isEmpty()) {
                                return ToolResponse.error("trays must be like A2 or A2,HT1 (A1-D4, HT1-HT8, Ext)");
                            }
                            slot = parsed.get().get(0);
                            extra = parsed.get().subList(1, parsed.get().size());
                        }
                    }
                    final String type = filament == null || filament.isBlank() ? o.filamentType()
                            : "any".equalsIgnoreCase(filament.trim()) ? null : filament.trim().toUpperCase(Locale.ROOT);
                    String col = o.filamentColor();
                    if (colour != null && !colour.isBlank()) {
                        if ("any".equalsIgnoreCase(colour.trim())) {
                            col = null;
                        } else {
                            final Optional<FilamentColor> c = FilamentColor.byLabel(colour);
                            if (c.isEmpty()) {
                                return ToolResponse.error("colour must be one of " + colourNames());
                            }
                            col = c.get().label();
                        }
                    }
                    MappingPart n = new MappingPart(o.source(), o.path(), o.plateId(), copies > 0 ? copies : o.copiesPerUnit(),
                            slot, type, col, o.variants(), o.variantYields(), extra);
                    if (plate > 0 && plate != o.plateId()) {
                        // Another plate is another part, with an H2D file of its own (or none) - not this one's.
                        n = catalog.resolve(new MappingPart(n.source(), n.path(), plate, n.copiesPerUnit(), n.amsSlot(),
                                n.filamentType(), n.filamentColor(), null, null, n.extraSlots()));
                        if (n.plateId() != plate) {
                            return ToolResponse.error("%s has no plate %d".formatted(o.path(), plate));
                        }
                    }
                    final String what = "change %s %s part\n  from %s\n  to   %s".formatted(market.toLowerCase(Locale.ROOT), key,
                            describe(o), describe(n));
                    if (!confirm) {
                        return preview(what);
                    }
                    parts.set(idx.get(0), n);
                    if (etsy) {
                        final EtsyMappingService.MappingEntry e = etsyMappings.entries().get(key);
                        etsyMappings.putByKey(key, new EtsyMappingService.MappingEntry(parts, e == null ? null : e.productCode()));
                    } else {
                        final EbayMappingService.MappingEntry e = ebayMappings.entries().get(key);
                        ebayMappings.putByKey(key, new EbayMappingService.MappingEntry(parts, e == null ? null : e.productCode()));
                    }
                    return done(null, what);
                }));
    }

    private static String describe(final MappingPart p) {
        return OrderTools.part(p) + trayList(p) + (p.variants().isEmpty() ? "" : " (+ " + String.join(", ", p.variants().keySet()) + " file)");
    }

    private static String trayList(final MappingPart p) {
        return p.extraSlots().isEmpty() ? "" : " + " + String.join(",", p.extraSlots().stream().map(FarmTools::trayLabel).toList());
    }

    // ---------------------------------------------------------------------------------------------------------
    // pure helpers (tested)
    // ---------------------------------------------------------------------------------------------------------

    /** "A2,HT1" -> [1, 128]; empty when any part isn't a tray. */
    static Optional<List<Integer>> parseTrays(final String trays) {
        final List<Integer> out = new ArrayList<>();
        for (final String t : trays.split("[,;+ ]+")) {
            if (t.isBlank()) {
                continue;
            }
            final Optional<Integer> s = PrintTools.parseTray(t);
            if (s.isEmpty()) {
                return Optional.empty();
            }
            out.add(s.get());
        }
        return out.isEmpty() ? Optional.empty() : Optional.of(out);
    }

    /** Printer tray number to the (ams_id, tray_id) pair the AMS commands take. */
    static int[] amsAndTray(final int slot) {
        if (slot == BambuConst.AMS_TRAY_VIRTUAL) {
            return new int[] {255, BambuConst.AMS_TRAY_VIRTUAL};
        }
        if (slot >= 128) {
            return new int[] {slot, 0};
        }
        return new int[] {slot / 4, slot % 4};
    }

    /** "A".."D" -> 0..3, "HT1".. -> 128.. */
    static Optional<Integer> amsId(final String ams) {
        if (ams == null) {
            return Optional.empty();
        }
        final String a = ams.trim().toUpperCase(Locale.ROOT);
        if (a.matches("[A-D]")) {
            return Optional.of(a.charAt(0) - 'A');
        }
        if (a.matches("HT[1-8]")) {
            return Optional.of(127 + Integer.parseInt(a.substring(2)));
        }
        return Optional.empty();
    }

    /**
     * A filament by code (GFB98), name (Generic ASA), enum name, or bare type (ASA) - a type picks the Generic
     * profile of that type, else the first one of it.
     */
    static Optional<Filament> resolveFilament(final String s) {
        if (s == null || s.isBlank()) {
            return Optional.empty();
        }
        final String q = s.trim();
        for (final Filament f : Filament.values()) {
            if (f != Filament.UNKNOWN && (f.getCode().equalsIgnoreCase(q) || f.getDescription().equalsIgnoreCase(q) || f.name().equalsIgnoreCase(q))) {
                return Optional.of(f);
            }
        }
        final String type = q.toUpperCase(Locale.ROOT).replace(' ', '-');
        Filament first = null;
        for (final Filament f : Filament.values()) {
            if (f != Filament.UNKNOWN && f.getType().getDescription().equalsIgnoreCase(type)) {
                if (f.getDescription().startsWith("Generic")) {
                    return Optional.of(f);
                }
                if (first == null) {
                    first = f;
                }
            }
        }
        return Optional.ofNullable(first);
    }

    /** #RRGGBB or a colour name -> the tray's RRGGBBAA. */
    static Optional<String> trayColour(final String colour) {
        final String c = colour.trim();
        if (c.matches("#?[0-9a-fA-F]{6}")) {
            return Optional.of(c.replace("#", "").toUpperCase(Locale.ROOT) + "FF");
        }
        if (c.matches("#?[0-9a-fA-F]{8}")) {
            return Optional.of(c.replace("#", "").toUpperCase(Locale.ROOT));
        }
        return FilamentColor.byLabel(c).map(fc -> fc.hex().replace("#", "").toUpperCase(Locale.ROOT) + "FF");
    }

    private static String colourNames() {
        return String.join(", ", java.util.Arrays.stream(FilamentColor.values()).map(FilamentColor::label).toList());
    }

    /** The given temperatures, or the type's usual nozzle range for whichever was left at 0. */
    static int[] temps(final FilamentType type, final int min, final int max) {
        final int[] d = switch (type) {
            case PLA, PLA_AERO, PLA_CF -> new int[] {190, 230};
            case PETG, PETGCF, PETCF -> new int[] {220, 260};
            case ABS, ASA -> new int[] {240, 270};
            case HIPS -> new int[] {220, 270};
            case TPU -> new int[] {200, 240};
            case PC -> new int[] {260, 290};
            case PA, PACF, PA6CF -> new int[] {260, 300};
            case PVA -> new int[] {190, 230};
            default -> new int[] {190, 250};
        };
        return new int[] {min > 0 ? min : d[0], max > 0 ? max : d[1]};
    }

    private static String pick(final String given, final String old) {
        return given == null || given.isBlank() ? old : given.trim();
    }

    // ---------------------------------------------------------------------------------------------------------
    // shared
    // ---------------------------------------------------------------------------------------------------------

    private Optional<ToolResponse> idleOnly(final BambuPrinter p) {
        final BambuConst.GCodeState s = p.getGCodeState();
        if (s.isPrinting() || s == BambuConst.GCodeState.PAUSE || s == BambuConst.GCodeState.PREPARE) {
            return Optional.of(ToolResponse.error("%s is busy (%s) - only on an idle printer".formatted(p.getName(), s)));
        }
        return Optional.empty();
    }

    private ToolResponse control(final Supplier<ToolResponse> body) {
        if (audit.caller().orElse(null) != McpAccessFilter.Access.CONTROL) {
            return ToolResponse.error("this tool needs the MCP control token; this connection uses the read token");
        }
        return body.get();
    }

    private Optional<BambuPrinters.PrinterDetail> detail(final String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return printers.getPrintersDetail().stream().filter(d -> d.name().equalsIgnoreCase(name.trim())).findFirst();
    }

    private Optional<BambuPrinter> printer(final String name) {
        return detail(name).map(BambuPrinters.PrinterDetail::printer);
    }

    private ToolResponse unknown(final String printer) {
        final String names = String.join(", ", printers.getPrintersDetail().stream().map(BambuPrinters.PrinterDetail::name).sorted().toList());
        return ToolResponse.error("no printer named '%s' (printers: %s)".formatted(printer, names));
    }

    private static ToolResponse preview(final String what) {
        return ToolResponse.success("NOT DONE - confirmation needed. This would " + what
                + ". Call again with confirm=true once the user has agreed.");
    }

    private ToolResponse done(final String printer, final String what) {
        try {
            notifications.notifyEvent("mcp_action", printer == null ? "Agent" : printer, "Agent " + what);
        } catch (RuntimeException ex) {
            Log.warnf("MCP: could not send the mcp_action notification: %s", ex.getMessage());
        }
        return ToolResponse.success("Done: " + what);
    }
}
