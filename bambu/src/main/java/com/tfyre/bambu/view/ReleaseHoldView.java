package com.tfyre.bambu.view;

import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.DispatchQueueService;
import com.tfyre.bambu.printer.FaultHoldService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.BeforeEvent;
import com.vaadin.flow.router.HasUrlParameter;
import com.vaadin.flow.router.OptionalParameter;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.router.RouterLink;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.util.Optional;

/**
 * Where the "Release hold" button on an alert lands: {@code /release-hold/<printer>}. Like {@link BedClearedView}, the
 * link only opens the page, so a link preview can't put a printer back to work.
 */
@Route(value = "release-hold", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Release hold")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class ReleaseHoldView extends VerticalLayout implements HasUrlParameter<String> {

    @Inject
    BambuPrinters printers;
    @Inject
    FaultHoldService holds;
    @Inject
    DispatchQueueService dispatchQueue;

    private String printerName = "";

    @Override
    public void setParameter(final BeforeEvent event, @OptionalParameter final String parameter) {
        printerName = parameter == null ? "" : parameter;
    }

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        removeAll();
        final RouterLink overview = new RouterLink("Open the Overview", OverviewView.class);
        if (printers.getPrinter(printerName).isEmpty()) {
            add(new H3("Release hold"), new Span("There is no printer called '%s'.".formatted(printerName)), overview);
            return;
        }
        final Optional<FaultHoldService.Hold> hold = holds.get(printerName);
        if (hold.isEmpty()) {
            add(new H3(printerName), new Span("%s isn't held. It takes jobs as usual.".formatted(printerName)), overview);
            return;
        }
        final FaultHoldService.Hold h = hold.get();
        final Span result = new Span("Held %s: %s. Once it's fixed, put it back to work. The bed is still checked before each start."
                .formatted(h.age(), h.reason() == null || h.reason().isBlank() ? h.shortReason() : h.reason()));
        final Button confirm = new Button("Put %s back to work".formatted(printerName));
        confirm.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_LARGE);
        confirm.addClickListener(e -> {
            if (holds.release(printerName, "alert link")) {
                dispatchQueue.passNow();
            }
            result.setText("Done. %s takes order jobs and queued prints again.".formatted(printerName));
            result.getStyle().setColor("var(--lumo-success-text-color)");
            confirm.setEnabled(false);
        });
        add(new H3(printerName), result, confirm, overview);
    }
}
