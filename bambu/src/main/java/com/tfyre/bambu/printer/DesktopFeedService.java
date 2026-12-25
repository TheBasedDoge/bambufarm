package com.tfyre.bambu.printer;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The farm at a glance for a desktop widget (the Rainmeter skin in {@code desktop/rainmeter}), served by
 * {@link com.tfyre.bambu.security.DesktopFeedServlet} at {@code GET /api/desktop}.
 * <p>
 * Plain text, one record per line, fields split by {@code |} (never inside a field), so a skin can read it without
 * a JSON parser. The first field names the record:
 * <pre>
 * v|1                                       format version
 * time|15:49|2026-12-10T15:49:03-05:00       farm clock: short, then full
 * farm|TONE|headline                         the header chip's sentence; TONE is BAD, WARN, OK or QUIET
 * stats|open|needYou|ready|printing|waiting|doneToday|failedToday|free
 *                                            open orders, of them needing a person / ready to ship / printing;
 *                                            print jobs waiting; prints finished and failed today; free printers
 * p|name|TONE|STATE|job|percent|minutesLeft|detail|trays|activeTray
 *                                            one per printer, by name. STATE: PRINTING, PAUSED, CLEAR_BED, FAILED,
 *                                            HELD, FAULT, IDLE, OFFLINE or OTHER. job: the file being printed, blank when idle.
 *                                            detail: the farm's own line for the printer (reasons, "free in 1h 5m").
 *                                            trays: the AMS slots in order, comma-separated - RRGGBB for a loaded
 *                                            slot, "?" loaded with no colour read, "-" empty - then the external
 *                                            spool as "x" + RRGGBB (or "x?") when it reports one. activeTray: index
 *                                            in that list of the slot feeding the current print, -1 when none.
 *                                            (trays and activeTray were added later in v1; readers ignore extra fields)
 * a|HH:MM|printer|event|message              up to 3 alerts from the last 6 hours, newest first
 * end                                        the feed is complete
 * </pre>
 * Read-only: the skin opens the farm for anything it wants done.
 */
@ApplicationScoped
public class DesktopFeedService {

    static final Set<String> ALERT_EVENTS = Set.of("error", "fail", "failure_detected", "print_empty", "ams_retry",
            "auto_queue_skipped", "dispatch_blocked");
    static final int MAX_ALERTS = 3;
    static final int ALERT_HOURS = 6;

    /** One printer row, before formatting. */
    record Row(String name, FarmStatusService.Tone tone, String state, String job, int percent, int minutesLeft, String detail,
            String trays, int activeTray) {

        Row(String name, FarmStatusService.Tone tone, String state, String job, int percent, int minutesLeft, String detail) {
            this(name, tone, state, job, percent, minutesLeft, detail, "", -1);
        }
    }

    /** The trays field and the active slot's index in it. */
    record Trays(String list, int active) {
    }

    /** The order counts in the stats line. */
    record Orders(int open, int needYou, int ready, int printing) {
    }

    @Inject
    FarmStatusService farmStatus;
    @Inject
    BambuPrinters printers;
    @Inject
    OrderBoardService orderBoard;
    @Inject
    EtsyOrderPollingService etsyPolling;
    @Inject
    EbayOrderPollingService ebayPolling;
    @Inject
    PrintHistoryService history;
    @Inject
    NotificationService notifications;
    @Inject
    DispatchQueueService dispatch;

    public String feed() {
        final FarmStatusService.Status status = farmStatus.status();
        final List<Row> rows = new ArrayList<>();
        for (final BambuPrinters.PrinterDetail d : printers.getPrintersDetail()) {
            rows.add(row(d.printer(), farmStatus.line(d)));
        }
        rows.sort(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER));
        final int waiting = waiting(status);
        final long free = status.printers().stream()
                .filter(l -> !l.inJob() && !l.isHeld() && l.tone() == FarmStatusService.Tone.QUIET && l.text().startsWith("Free"))
                .count();
        final PrintHistoryService.TodayStats today = history.getTodayStats();
        return format(OffsetDateTime.now(), status.tone(), status.headline(), orders(), waiting, today.finished(),
                today.failed(), (int) free, rows, alerts(OffsetDateTime.now()));
    }

    /** Jobs not yet on a printer: the shared pool plus every printer's own queue - the number the header uses. */
    private int waiting(final FarmStatusService.Status status) {
        return dispatch.size() + status.printers().stream().mapToInt(FarmStatusService.PrinterLine::queued).sum();
    }

    private Orders orders() {
        final Map<OrderBoardService.Stage, Integer> n = new EnumMap<>(OrderBoardService.Stage.class);
        for (final EtsyApiClient.Receipt r : etsyPolling.getReceipts()) {
            n.merge(orderBoard.entry("etsy", String.valueOf(r.receiptId()), OrderBoardService.label(r)).stage(), 1, Integer::sum);
        }
        for (final EbayApiClient.Order o : ebayPolling.getOrders()) {
            n.merge(orderBoard.entry("ebay", o.orderId(), OrderBoardService.label(o)).stage(), 1, Integer::sum);
        }
        final int open = n.values().stream().mapToInt(Integer::intValue).sum();
        final int needYou = n.entrySet().stream().filter(e -> e.getKey().needsYou()).mapToInt(Map.Entry::getValue).sum();
        return new Orders(open, needYou, n.getOrDefault(OrderBoardService.Stage.READY, 0),
                n.getOrDefault(OrderBoardService.Stage.PRINTING, 0));
    }

    static Row row(final BambuPrinter p, final FarmStatusService.PrinterLine l) {
        final BambuConst.GCodeState g = p.getGCodeState();
        final String state;
        if (l.isHeld()) {
            state = "HELD";
        } else if (l.paused()) {
            state = "PAUSED";
        } else if (l.tone() == FarmStatusService.Tone.BAD && !l.canClear()) {
            state = "FAULT";
        } else if (l.inJob()) {
            state = "PRINTING";
        } else if (l.canClear()) {
            state = g == BambuConst.GCodeState.FAILED ? "FAILED" : "CLEAR_BED";
        } else if (g == BambuConst.GCodeState.OFFLINE || g == BambuConst.GCodeState.UNKNOWN) {
            state = "OFFLINE";
        } else if (l.text().startsWith("Free")) {
            state = "IDLE";
        } else {
            state = "OTHER";
        }
        final String job = l.inJob() || l.canClear() ? jobName(p.getSubtaskName().orElse("")) : "";
        final int left = l.inJob() ? Math.max(0, p.getRemainingMinutes()) : 0;
        final Trays t = trays(p.getAmsTrayTypes(), p.getAmsTrayColors(), l.inJob() ? p.getActiveTrayId() : -1);
        return new Row(l.name(), l.tone(), state, job, l.percent(), left, l.text(), t.list(), t.active());
    }

    /**
     * Every slot of every AMS unit that reported a loaded tray (slots 0-15, four per unit), in order, then the
     * external spool. Empty slots are absent from the printer's maps, so a unit shows as four slots as soon as
     * one of them holds filament.
     */
    static Trays trays(final Map<Integer, String> types, final Map<Integer, String> colors, final int activeId) {
        final int maxSlot = types.keySet().stream().filter(k -> k >= 0 && k < 16).mapToInt(Integer::intValue).max().orElse(-1);
        final List<String> out = new ArrayList<>();
        int active = -1;
        if (maxSlot >= 0) {
            for (int slot = 0; slot < (maxSlot / 4 + 1) * 4; slot++) {
                if (slot == activeId) {
                    active = out.size();
                }
                out.add(types.containsKey(slot) ? color(colors.get(slot), "") : "-");
            }
        }
        if (types.containsKey(BambuConst.AMS_TRAY_VIRTUAL)) {
            if (activeId == BambuConst.AMS_TRAY_VIRTUAL) {
                active = out.size();
            }
            out.add(color(colors.get(BambuConst.AMS_TRAY_VIRTUAL), "x"));
        }
        return new Trays(String.join(",", out), active);
    }

    private static String color(final String rgba, final String prefix) {
        return prefix + (rgba != null && rgba.matches("(?i)[0-9a-f]{6}([0-9a-f]{2})?") ? rgba.substring(0, 6).toUpperCase() : "?");
    }

    /** "Desk Organizer.gcode.3mf" reads as "Desk Organizer". */
    static String jobName(final String subtask) {
        return subtask.replaceAll("(?i)(\\.gcode)?\\.3mf$", "").replaceAll("(?i)\\.gcode$", "").strip();
    }

    private List<NotificationService.LogEntry> alerts(final OffsetDateTime now) {
        final OffsetDateTime since = now.minusHours(ALERT_HOURS);
        final List<NotificationService.LogEntry> out = new ArrayList<>();
        for (final NotificationService.LogEntry e : notifications.getLog()) {
            if (out.size() >= MAX_ALERTS) {
                break;
            }
            if (!ALERT_EVENTS.contains(e.event())) {
                continue;
            }
            try {
                if (OffsetDateTime.parse(e.timestamp()).isBefore(since)) {
                    break; // newest first: everything after this is older still
                }
            } catch (RuntimeException ex) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    static String format(final OffsetDateTime now, final FarmStatusService.Tone tone, final String headline, final Orders orders,
            final int waiting, final int doneToday, final int failedToday, final int free, final List<Row> rows,
            final List<NotificationService.LogEntry> alerts) {
        final StringBuilder b = new StringBuilder("v|1\n");
        line(b, "time", now.format(DateTimeFormatter.ofPattern("HH:mm")), now.withNano(0).toString());
        line(b, "farm", tone.name(), clean(headline, 120));
        line(b, "stats", orders.open(), orders.needYou(), orders.ready(), orders.printing(), waiting, doneToday, failedToday, free);
        for (final Row r : rows) {
            line(b, "p", clean(r.name(), 30), r.tone().name(), r.state(), clean(r.job(), 80), Math.max(0, Math.min(100, r.percent())),
                    r.minutesLeft(), clean(r.detail(), 120), r.trays(), r.activeTray());
        }
        for (final NotificationService.LogEntry e : alerts) {
            String hhmm = "";
            try {
                hhmm = OffsetDateTime.parse(e.timestamp()).atZoneSameInstant(now.getOffset()).format(DateTimeFormatter.ofPattern("HH:mm"));
            } catch (RuntimeException ex) {
                // keep blank
            }
            line(b, "a", hhmm, clean(e.printer(), 30), e.event(), clean(e.message(), 160));
        }
        return b.append("end\n").toString();
    }

    private static void line(final StringBuilder b, final Object... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                b.append('|');
            }
            b.append(fields[i]);
        }
        b.append('\n');
    }

    /** One line, no field separator, at most {@code max} characters (with "..." when cut). */
    static String clean(final String s, final int max) {
        if (s == null) {
            return "";
        }
        final String t = s.replace('|', '/').replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\*\\*|__", "").strip();
        return t.length() <= max ? t : t.substring(0, max - 3).strip() + "...";
    }
}
