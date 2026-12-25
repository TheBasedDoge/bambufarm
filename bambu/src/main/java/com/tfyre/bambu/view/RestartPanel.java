package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.BambuPrinter;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.settings.EnvSettingsService;
import com.tfyre.bambu.settings.EnvSettingsService.Restart;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import java.io.IOException;
import java.util.List;
import java.util.Set;

/** Says that saved settings are waiting for a restart, and does the restart where something starts the app again. */
final class RestartPanel extends Div {

    private final EnvSettingsService settings;
    private final BambuPrinters printers;
    private final String user;

    RestartPanel(final EnvSettingsService settings, final BambuPrinters printers, final String user) {
        this.settings = settings;
        this.printers = printers;
        this.user = user;
        addClassName("restart-panel");
        refresh();
    }

    void refresh() {
        removeAll();
        final Set<String> waiting;
        try {
            waiting = settings.waitingForRestart();
        } catch (IOException ex) {
            setVisible(false);
            return;
        }
        setVisible(!waiting.isEmpty());
        final boolean byHand = settings.restartMode() == Restart.BY_HAND;
        add(new Span("%s saved. %s".formatted(waiting.size() == 1 ? "1 change is" : waiting.size() + " changes are",
                byHand ? "Restart the app to use them." : "They take effect when the app restarts.")));
        if (!byHand) {
            final Button restart = new Button("Restart now", e -> confirm());
            restart.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
            add(restart);
        }
    }

    private void confirm() {
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Restart the app?");
        dialog.setMaxWidth("480px");
        final List<String> printing = printers.getPrinters().stream()
                .filter(p -> p.getGCodeState().isPrinting()).map(BambuPrinter::getName).sorted().toList();
        dialog.add(new Paragraph("The app is away for about a minute, and so are its checks and alerts."));
        if (!printing.isEmpty()) {
            dialog.add(new Paragraph(("Printing now: %s. The printers carry on by themselves, but a print that ends while the app is "
                    + "away can go missing from the history and from its order.").formatted(String.join(", ", printing))));
        }
        if (settings.restartMode() == Restart.CONTAINER) {
            dialog.add(new Paragraph("Docker starts the app again if its compose file says restart: always, as the one that comes with it does."));
        }
        final Button restart = new Button("Restart", e -> {
            dialog.close();
            removeAll();
            add(new Span("Restarting. This page reloads when the app is back."));
            getElement().executeJs("""
                    const back = async () => {
                        try {
                            const r = await fetch('favicon.svg', { cache: 'no-store' });
                            if (r.ok) { location.reload(); return; }
                        } catch (e) { /* still away */ }
                        setTimeout(back, 2000);
                    };
                    setTimeout(back, 8000);""")
                    // After the answer, so the browser has the script before the app goes
                    .then(ignored -> settings.restart(user), ignored -> settings.restart(user));
        });
        restart.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.getFooter().add(new Button("Cancel", e -> dialog.close()), restart);
        dialog.open();
    }
}
