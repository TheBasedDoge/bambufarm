package com.tfyre.bambu.view;

import com.tfyre.bambu.YesNoCancelDialog;
import com.tfyre.bambu.printer.DispatchQueueService;
import com.tfyre.bambu.printer.FaultHoldService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;

/**
 * The "HELD" badge and the Hold / Release hold actions, the same on every page that shows a printer (Dashboard,
 * Overview, Farm, Automation, Cameras, the header list).
 * <p>
 * 2026-11-22: the H2D stayed held for nine days unnoticed - the hold showed only in an idle printer's status line,
 * and it was released by "Bed cleared". A hold now has its own badge, visible while the printer prints, and its
 * own buttons. See {@link FaultHoldService}.
 */
public final class HoldUi {

    private HoldUi() {
    }

    /** "HELD · clogged" - red, with the full story in the tooltip. */
    public static Span badge(final FaultHoldService.Hold hold) {
        final Span s = new Span("HELD · " + hold.shortReason());
        s.addClassName("hold-badge");
        s.setTitle(tooltip(hold));
        return s;
    }

    /** Updates a badge kept on screen: shown with the hold's text, or hidden. */
    public static void update(final Span badge, final java.util.Optional<FaultHoldService.Hold> hold) {
        badge.setVisible(hold.isPresent());
        hold.ifPresent(h -> {
            badge.setText("HELD · " + h.shortReason());
            badge.setTitle(tooltip(h));
        });
    }

    public static Span emptyBadge() {
        final Span s = new Span();
        s.addClassName("hold-badge");
        s.setVisible(false);
        return s;
    }

    private static String tooltip(final FaultHoldService.Hold h) {
        final String who = h.by() == null || h.by().isBlank() ? "" : " by " + h.by();
        return "%s - held %s%s. Takes no order jobs or queued prints until someone presses Release hold."
                .formatted(h.manual() ? h.reason() : "%s: %s".formatted(h.cause(), h.reason()), h.age(), who);
    }

    /** Asks why ("clogged"), then holds the printer. */
    public static void askHold(final String printer, final String by, final FaultHoldService holds, final Runnable after) {
        final Dialog d = new Dialog();
        d.setHeaderTitle("Hold " + printer);
        final Span help = new Span("%s takes no order jobs or queued prints until you press Release hold. Prints you start yourself still run."
                .formatted(printer));
        help.getStyle().set("font-size", "var(--lumo-font-size-s)").set("max-width", "380px").set("display", "block");
        final TextField why = new TextField("Why");
        why.setPlaceholder("e.g. clogged, nozzle swap");
        why.setMaxLength(80);
        why.setWidthFull();
        d.add(new VerticalLayout(help, why));
        final Button hold = new Button("Hold", e -> {
            holds.holdManual(printer, why.getValue(), by);
            Notification.show("%s held - it takes no automatic work until released".formatted(printer));
            d.close();
            after.run();
        });
        hold.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_ERROR);
        d.getFooter().add(new Button("Cancel", e -> d.close()), hold);
        d.open();
        why.focus();
    }

    /** Confirms, releases, and lets the dispatcher use the printer straight away. */
    public static void askRelease(final String printer, final String by, final FaultHoldService holds,
            final DispatchQueueService dispatch, final Runnable after) {
        final String what = holds.get(printer).map(h -> " (held: %s, %s)".formatted(h.shortReason(), h.age())).orElse("");
        YesNoCancelDialog.show("Release %s%s?\n\nIt goes back to taking order jobs and queued prints - the camera still checks the bed before each start."
                .formatted(printer, what), ync -> {
                    if (!ync.isConfirmed()) {
                        return;
                    }
                    if (holds.release(printer, by)) {
                        dispatch.passNow();
                        Notification.show("%s released".formatted(printer));
                    }
                    after.run();
                });
    }

    public static Button holdButton(final String printer, final String by, final FaultHoldService holds, final Runnable after) {
        final Button b = new Button("Hold", e -> askHold(printer, by, holds, after));
        b.setTooltipText("Keep automatic work off this printer (clogged, maintenance...)");
        return b;
    }

    public static Button releaseButton(final String printer, final String by, final FaultHoldService holds,
            final DispatchQueueService dispatch, final Runnable after) {
        final Button b = new Button("Release hold", e -> askRelease(printer, by, holds, dispatch, after));
        b.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        return b;
    }
}
