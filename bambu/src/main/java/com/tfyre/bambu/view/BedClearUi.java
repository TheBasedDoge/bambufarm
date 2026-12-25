package com.tfyre.bambu.view;

import com.tfyre.bambu.YesNoCancelDialog;
import com.tfyre.bambu.printer.BambuConst;
import com.tfyre.bambu.printer.BambuPrinter;
import com.tfyre.bambu.printer.BedClearService;
import com.tfyre.bambu.printer.DispatchQueueService;
import com.tfyre.bambu.printer.HmsCodes;
import com.vaadin.flow.component.notification.Notification;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * "Clear all beds", shared by the Overview's top bar and the Dashboard's header so both mark the same beds and ask
 * the same question.
 */
public final class BedClearUi {

    private BedClearUi() {
    }

    /**
     * Finished or failed, not yet marked clear, and no printer fault showing - by name. Wider than a card's "Bed
     * cleared" button, which hides on a held printer or a failed bed check: those beds still need marking once
     * emptied.
     */
    public static List<String> bedsToClear(final Collection<BambuPrinter> printers, final BedClearService bedClear) {
        return printers.stream()
                .filter(p -> p.getGCodeState() == BambuConst.GCodeState.FINISH || p.getGCodeState() == BambuConst.GCodeState.FAILED)
                .filter(p -> !bedClear.isCleared(p.getName()))
                .filter(p -> HmsCodes.problems(p).isEmpty())
                .map(BambuPrinter::getName)
                .sorted(Comparator.naturalOrder())
                .toList();
    }

    /** "Clear 1 bed" / "Clear 3 beds". */
    public static String label(final int beds) {
        return beds == 1 ? "Clear 1 bed" : "Clear %d beds".formatted(beds);
    }

    /**
     * Same as pressing "Bed cleared" on each card, so each printer's next start skips the camera check the same
     * way. Asks first, naming the printers: a bed marked clear with a part still on it means the next job prints
     * into it.
     *
     * @param by    who / where, for the bed-clear log ("Dashboard (all beds)")
     * @param after run after marking (or when there was nothing to mark), e.g. a refresh
     */
    public static void askClearAll(final List<String> names, final String by, final BedClearService bedClear,
            final DispatchQueueService dispatch, final Runnable after) {
        if (names.isEmpty()) {
            Notification.show("No beds waiting to be cleared");
            after.run();
            return;
        }
        YesNoCancelDialog.show(("Mark the bed clear on %s?\n\nOnly if you have taken every part off: "
                + "the next job on each starts without a camera check.").formatted(String.join(", ", names)), ync -> {
                    if (!ync.isConfirmed()) {
                        return;
                    }
                    final long done = names.stream().filter(n -> bedClear.markCleared(n, by)).count();
                    if (done > 0) {
                        dispatch.passNow();
                    }
                    Notification.show("Marked %d bed%s clear".formatted(done, done == 1 ? "" : "s"));
                    after.run();
                });
    }
}
