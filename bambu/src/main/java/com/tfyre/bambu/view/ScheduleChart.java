package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.ScheduleService;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * The production schedule on the Automation page: a row per printer, its current print as a solid bar and the work
 * the dispatcher would give it next as hatched, estimated bars, against the clock. Redrawn only when what it shows
 * has changed.
 */
final class ScheduleChart extends Div {

    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h a", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);
    private static final DateTimeFormatter NOW = DateTimeFormatter.ofPattern("h:mm", Locale.ENGLISH);
    /** Never less than this much ahead of now, so a quiet farm still reads as a schedule. */
    private static final Duration MIN_AHEAD = Duration.ofHours(5);
    /** Never more than this much in all, so one long plan doesn't squash everything else to slivers. */
    private static final Duration MAX_SPAN = Duration.ofHours(24);
    /** How far back a current print's start is shown; a 20-hour print is shown from here. */
    private static final Duration MAX_BEHIND = Duration.ofHours(3);

    private String shown = "";

    ScheduleChart() {
        this(false);
    }

    /**
     * @param collapsible the title row folds the chart away and back (the Overview); remembered per browser, so the
     *                    wall display keeps its choice across reloads
     */
    ScheduleChart(final boolean collapsible) {
        addClassName("schedule");
        if (collapsible) {
            addClassName("collapsible");
            // On the root, which outlives every redraw (show() replaces the children, never this element).
            getElement().executeJs("""
                    const root = this;
                    const key = 'bambu.schedule.collapsed';
                    let c = false;
                    try { c = localStorage.getItem(key) === '1'; } catch (e) { }
                    root.toggleAttribute('collapsed', c);
                    root.addEventListener('click', (e) => {
                        if (!e.target.closest('.schedule-head')) { return; }
                        const now = !root.hasAttribute('collapsed');
                        root.toggleAttribute('collapsed', now);
                        try { localStorage.setItem(key, now ? '1' : '0'); } catch (err) { }
                    });""");
        }
    }

    /** Draws {@code s}, unless it would look exactly like what is on screen. */
    void show(final ScheduleService.Schedule s) {
        final String key = fingerprint(s);
        if (key.equals(shown)) {
            return;
        }
        shown = key;
        removeAll();
        final ZoneId zone = ZoneId.systemDefault();

        // The window: from the earliest current print (at most 3 h back), to the last planned end.
        Instant from = s.now().minus(Duration.ofMinutes(30));
        Instant to = s.now().plus(MIN_AHEAD);
        for (final ScheduleService.Row r : s.rows()) {
            for (final ScheduleService.Bar b : r.bars()) {
                if (b.start().isBefore(from)) {
                    from = b.start();
                }
                if (b.end().isAfter(to)) {
                    to = b.end();
                }
            }
        }
        if (from.isBefore(s.now().minus(MAX_BEHIND))) {
            from = s.now().minus(MAX_BEHIND);
        }
        from = from.atZone(zone).truncatedTo(ChronoUnit.HOURS).toInstant();
        if (to.isAfter(from.plus(MAX_SPAN))) {
            to = from.plus(MAX_SPAN);
        }
        final ZonedDateTime toZ = to.atZone(zone);
        to = (toZ.truncatedTo(ChronoUnit.HOURS).equals(toZ) ? toZ : toZ.truncatedTo(ChronoUnit.HOURS).plusHours(1)).toInstant();
        final double span = Duration.between(from, to).toSeconds();
        final Instant start = from;

        final Div head = new Div();
        head.addClassName("schedule-head");
        final H4 title = new H4(new Span("Production schedule"), chevron());
        final Div legend = new Div(legend("printing", "Printing"), legend("paused", "Paused"),
                legend("waiting", "Awaiting bed clear"), legend("planned", "Planned (estimate)"));
        legend.addClassName("schedule-legend");
        head.add(title, legend);
        add(head);

        final Div grid = new Div();
        grid.addClassName("schedule-grid");
        // Corner, then the hour ruler.
        final Span count = new Span("%d printer%s".formatted(s.rows().size(), s.rows().size() == 1 ? "" : "s"));
        count.addClassName("schedule-corner");
        final Div ruler = new Div();
        ruler.addClassName("schedule-ruler");
        final long hours = Duration.between(from, to).toHours();
        final int step = hours > 16 ? 3 : hours > 9 ? 2 : 1;
        for (ZonedDateTime t = from.atZone(zone); !t.toInstant().isAfter(to); t = t.plusHours(step)) {
            final Span tick = new Span(HOUR.format(t));
            tick.addClassName("schedule-tick");
            final double at = Duration.between(start, t.toInstant()).toSeconds();
            tick.getStyle().set("left", pct(at, span));
            if (at / span > 0.96) {
                tick.addClassName("end"); // the last label reads leftwards from its line, or it's cut off
            }
            ruler.add(tick);
        }
        final Span nowFlag = new Span(NOW.format(s.now().atZone(zone)));
        nowFlag.addClassName("schedule-now-flag");
        nowFlag.getStyle().set("left", pct(Duration.between(start, s.now()).toSeconds(), span));
        ruler.add(nowFlag);
        grid.add(count, ruler);

        for (final ScheduleService.Row r : s.rows()) {
            final Div name = new Div(new Icon(VaadinIcon.PRINT), new Span(r.printer()));
            name.addClassName("schedule-name");
            if (r.note() != null) {
                final Span note = new Span(r.note());
                note.addClassName("schedule-note");
                name.add(note);
            }
            final Div lane = new Div();
            lane.addClassName("schedule-lane");
            for (ZonedDateTime t = from.atZone(zone); !t.toInstant().isAfter(to); t = t.plusHours(step)) {
                final Span line = new Span();
                line.addClassName("schedule-gridline");
                line.getStyle().set("left", pct(Duration.between(start, t.toInstant()).toSeconds(), span));
                lane.add(line);
            }
            for (final ScheduleService.Bar b : r.bars()) {
                if (!b.end().isAfter(from) || !b.start().isBefore(to)) {
                    continue;
                }
                final Instant a = b.start().isBefore(from) ? from : b.start();
                final Instant z = b.end().isAfter(to) ? to : b.end();
                final Div bar = new Div(new Span(b.label()));
                bar.addClassName("schedule-bar");
                bar.addClassName(switch (b.kind()) {
                    case PRINTING -> "printing";
                    case PAUSED -> "paused";
                    case WAITING_CLEAR -> "waiting";
                    case QUEUED, PLANNED -> "planned";
                });
                if (b.start().isBefore(from)) {
                    bar.addClassName("clipped-left");
                }
                if (b.end().isAfter(to)) {
                    bar.addClassName("clipped-right");
                }
                bar.getStyle().set("left", pct(Duration.between(start, a).toSeconds(), span))
                        .set("width", pct(Duration.between(a, z).toSeconds(), span));
                bar.getElement().setAttribute("title", tooltip(b, zone));
                lane.add(bar);
            }
            if (r.bars().isEmpty()) {
                final Span idle = new Span(r.note() == null ? "Free" : "");
                idle.addClassName("schedule-idle");
                lane.add(idle);
            }
            final Span nowLine = new Span();
            nowLine.addClassName("schedule-now");
            nowLine.getStyle().set("left", pct(Duration.between(start, s.now()).toSeconds(), span));
            lane.add(nowLine);
            grid.add(name, lane);
        }
        add(grid);

        if (!s.unplaced().isEmpty()) {
            final Div un = new Div(new Span("No printer can take %d waiting job%s right now (nothing loaded for %s): %s"
                    .formatted(s.unplaced().size(), s.unplaced().size() == 1 ? "" : "s",
                            s.unplaced().size() == 1 ? "it" : "them", String.join(", ", s.unplaced()))));
            un.addClassName("schedule-unplaced");
            add(un);
        }
    }

    /** Shown only when the chart can fold (CSS), turned by the collapsed attribute. */
    private static Span chevron() {
        final Span c = new Span("\u25BE");
        c.addClassName("schedule-chevron");
        return c;
    }

    private static Span legend(final String kind, final String text) {
        final Span dot = new Span();
        dot.addClassName("schedule-dot");
        dot.addClassName(kind);
        final Span s = new Span(dot, new Span(text));
        s.addClassName("schedule-legend-item");
        return s;
    }

    private static String tooltip(final ScheduleService.Bar b, final ZoneId zone) {
        final StringBuilder t = new StringBuilder(b.label());
        if (b.detail() != null && !b.detail().isBlank()) {
            t.append('\n').append(b.detail());
        }
        t.append('\n');
        if (b.kind() == ScheduleService.Kind.PRINTING || b.kind() == ScheduleService.Kind.PAUSED) {
            t.append("Started ").append(TIME.format(b.start().atZone(zone))).append(" · done about ")
                    .append(TIME.format(b.end().atZone(zone)));
        } else if (b.kind() == ScheduleService.Kind.WAITING_CLEAR) {
            t.append("Since ").append(TIME.format(b.start().atZone(zone))).append(" · cleared about ")
                    .append(TIME.format(b.end().atZone(zone))).append(" (estimate)");
        } else {
            t.append("About ").append(TIME.format(b.start().atZone(zone))).append(" – ").append(TIME.format(b.end().atZone(zone)))
                    .append(" (estimate)");
        }
        return t.toString();
    }

    private static String pct(final double part, final double whole) {
        return String.format(Locale.ENGLISH, "%.3f%%", Math.max(0, Math.min(100, part / whole * 100)));
    }

    /** What the chart shows, to the minute - a redraw only when that changes. */
    private static String fingerprint(final ScheduleService.Schedule s) {
        final StringBuilder k = new StringBuilder();
        k.append(s.now().getEpochSecond() / 60).append('|');
        for (final ScheduleService.Row r : s.rows()) {
            k.append(r.printer()).append(':').append(r.note()).append(':');
            for (final ScheduleService.Bar b : r.bars()) {
                k.append(b.kind()).append(b.label()).append(b.start().getEpochSecond() / 60).append('-')
                        .append(b.end().getEpochSecond() / 60).append(',');
            }
            k.append(';');
        }
        s.unplaced().forEach(u -> k.append(u).append(','));
        return k.toString();
    }
}
