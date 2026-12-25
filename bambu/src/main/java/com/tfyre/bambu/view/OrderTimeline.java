package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.OrderEventService;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * An order's timeline, folded under its card on the Orders page: one line per thing that happened to it, oldest
 * first. Built only when opened - most orders are never looked at this way.
 */
final class OrderTimeline {

    private static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("MMM d h:mm a");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a");

    private OrderTimeline() {
    }

    static Details folded(final OrderEventService events, final String market, final String orderId) {
        final Div body = new Div();
        final Details details = new Details("Timeline", body);
        details.setWidthFull();
        details.addOpenedChangeListener(e -> {
            if (e.isOpened()) {
                body.removeAll();
                body.add(build(events.timeline(market, orderId)));
            }
        });
        return details;
    }

    static Component build(final List<OrderEventService.Line> lines) {
        final Div list = new Div();
        list.getStyle().set("display", "grid").set("grid-template-columns", "auto auto 1fr").set("gap", "2px 10px")
                .set("font-size", "var(--lumo-font-size-s)").set("align-items", "baseline");
        if (lines.isEmpty()) {
            final Span none = new Span("Nothing recorded for this order yet.");
            none.getStyle().setColor("var(--lumo-secondary-text-color)");
            return none;
        }
        final ZoneId zone = ZoneId.systemDefault();
        LocalDate lastDay = null;
        boolean anyRebuilt = false;
        for (final OrderEventService.Line l : lines) {
            final LocalDate day = l.at().atZone(zone).toLocalDate();
            final Span when = new Span((day.equals(lastDay) ? TIME : DAY_TIME).format(l.at().atZone(zone)));
            lastDay = day;
            when.getStyle().setColor("var(--lumo-secondary-text-color)").set("white-space", "nowrap")
                    .set("font-variant-numeric", "tabular-nums").set("text-align", "right");

            final Span dot = new Span();
            dot.getStyle().set("width", "8px").set("height", "8px").set("border-radius", "50%")
                    .set("background", color(l.kind())).set("display", "inline-block").set("align-self", "start")
                    .set("margin-top", "0.45em");

            final Div what = new Div();
            if (l.printer() != null && !l.printer().isBlank()) {
                final Span chip = new Span(l.printer());
                chip.getStyle().set("font-weight", "600").set("margin-right", "6px");
                what.add(chip);
            }
            what.add(new Span(l.text()));
            if (l.count() > 1) {
                final Span times = new Span(" ×%d, last %s".formatted(l.count(), TIME.format(l.until().atZone(zone))));
                times.getStyle().setColor("var(--lumo-secondary-text-color)");
                what.add(times);
            }
            what.getStyle().set("overflow-wrap", "anywhere");
            if (l.reconstructed()) {
                anyRebuilt = true;
                what.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-style", "italic");
            }
            list.add(when, dot, what);
        }
        if (!anyRebuilt) {
            return list;
        }
        final Span note = new Span("Lines in italics were rebuilt from print history and past notifications - this "
                + "order was placed before its events were recorded.");
        note.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-xs)");
        final Div wrap = new Div(list, note);
        wrap.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "6px");
        return wrap;
    }

    static String color(final String kind) {
        return switch (kind == null ? "" : kind) {
            case OrderEventService.PRINTED, OrderEventService.READY, OrderEventService.SHIPPED -> "var(--lumo-success-color)";
            case OrderEventService.FAILED, OrderEventService.PROBLEM, OrderEventService.CANCELLED, OrderEventService.SKIPPED ->
                "var(--lumo-error-color)";
            case OrderEventService.BED, OrderEventService.RETRY, OrderEventService.HOLD, OrderEventService.WITHDRAWN ->
                "var(--lumo-warning-color, #e8a33d)";
            case OrderEventService.SENT, OrderEventService.STARTED, OrderEventService.RECEIVED, OrderEventService.QUEUED,
                    OrderEventService.STOCK -> "var(--lumo-primary-color)";
            default -> "var(--lumo-contrast-40pct)";
        };
    }
}
