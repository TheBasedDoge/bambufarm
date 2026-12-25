package com.tfyre.bambu.view;

import com.tfyre.bambu.MainLayout;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.certificate.CertificateBundle;
import com.tfyre.bambu.certificate.CertificateBundle.UnusableException;
import com.tfyre.bambu.certificate.CertificateFacts;
import com.tfyre.bambu.certificate.CertificateService;
import com.tfyre.bambu.certificate.CertificateService.Earlier;
import com.tfyre.bambu.certificate.CertificateService.Place;
import com.tfyre.bambu.certificate.CertificateService.Status;
import com.tfyre.bambu.security.SecurityUtils;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.streams.UploadHandler;
import io.quarkus.logging.Log;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;

/** Settings → Certificate: the farm's HTTPS certificate, how long it lasts, and putting in a new one. */
@Route(value = "certificate", layout = MainLayout.class)
@PageTitle("Certificate")
@RolesAllowed({ SystemRoles.ROLE_ADMIN })
public class CertificateView extends VerticalLayout implements NotificationHelper {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMMM d, yyyy").withZone(ZoneId.systemDefault());
    /** A full chain with its key is about 8 KB. */
    private static final int MAX_FILE = 256 * 1024;
    private static final int MAX_FILES = 6;

    @FunctionalInterface
    private interface Action {

        void run(String by) throws UnusableException, IOException;
    }

    @Inject
    CertificateService certificates;
    @Inject
    ScheduledExecutorService ses;

    private final Div content = new Div();
    /** The chosen files, in memory only, until the page is left or they are used. */
    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final Div verdict = new Div();
    private Optional<X509Certificate> current = Optional.empty();
    /** The address in the browser, without the port. */
    private String openedAt = "";

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        removeAll();
        addClassName("settings-page");
        content.addClassName("settings-groups");
        openedAt = Optional.ofNullable(VaadinRequest.getCurrent()).map(r -> r.getHeader("Host"))
                .map(h -> h.replaceFirst(":\\d+$", "").replaceAll("[\\[\\]]", "")).orElse("");
        add(PageTabs.SETTINGS.create(), new H3("Certificate"), content);
        load();
    }

    private static String user() {
        return SecurityUtils.getPrincipal().map(java.security.Principal::getName).orElse("unknown");
    }

    private static String day(final Date date) {
        return DAY.format(date.toInstant());
    }

    private void load() {
        files.clear();
        content.removeAll();
        final Status status = certificates.status();
        current = status.certificate();
        if (status.place() == Place.NONE) {
            content.add(box("No certificate to manage here", new Paragraph(
                    "This farm is opened without HTTPS of its own, so there is nothing to renew."),
                    help("If something in front of the farm adds HTTPS, such as Tailscale Serve, that has its own certificate and "
                            + "renews it itself. To watch another server's certificate, set Certificate to watch in App settings.")));
            return;
        }
        content.add(current.map(c -> statusBox(c, status)).orElseGet(() -> box("The certificate can't be read",
                new Paragraph(status.problem()), help("The address it looks at is Certificate to watch in App settings."))));
        if (status.place() == Place.APP) {
            content.add(box("Replace it", new Paragraph("The app uses the files named under Web server and log in App settings. "
                    + "Replace those files, then restart the app.")));
        } else if (!certificates.canReplace()) {
            content.add(box("Replace it", new Paragraph("The web server needs to be set up for this once. On the farm computer, "
                    + "double-click \"Set up certificate page\" in the project folder. The page is away for a few seconds, and "
                    + "nothing else restarts."),
                    help("Without it, replace the files in the farm folder by hand and run docker compose restart nginx there.")));
        } else {
            content.add(replaceBox());
            certificates.earlier().ifPresent(e -> content.add(earlierBox(e)));
        }
    }

    // ---- What is in use ----

    private Div statusBox(final X509Certificate c, final Status status) {
        final long days = CertificateFacts.daysLeft(c, Instant.now());
        final Span state = new Span(days < 0 ? "Expired on " + day(c.getNotAfter())
                : days == 0 ? "Ends within a day" : "Valid for %d more day%s".formatted(days, days == 1 ? "" : "s"));
        state.addClassName("certificate-state");
        state.getElement().setAttribute("data-tone", days < 7 ? "bad" : certificates.warnDays() > 0 && days < certificates.warnDays() ? "warn" : "ok");
        final Div box = box("In use now", state,
                fact("For", names(c)),
                fact("Issued by", CertificateFacts.issuer(c)),
                fact("Valid", "%s to %s".formatted(day(c.getNotBefore()), day(c.getNotAfter()))),
                fact("Browsers", browsers(c, status.chain())),
                fact("SHA-256 fingerprint", CertificateFacts.fingerprint(c)));
        box.add(help((certificates.warnDays() > 0
                ? "Alerts start %d days before it ends. Change that under Alerts in App settings.".formatted(certificates.warnDays())
                : "Alerts about it are off. Turn them on under Alerts in App settings.")
                + " The app doesn't renew it."));
        return box;
    }

    private static String names(final X509Certificate c) {
        final List<String> names = CertificateFacts.names(c);
        return names.isEmpty() ? "no address" : String.join(", ", names);
    }

    private String browsers(final X509Certificate c, final List<X509Certificate> chain) {
        if (!openedAt.isEmpty() && !CertificateFacts.covers(c, openedAt)) {
            return "Warn at %s, because the certificate isn't for that address".formatted(openedAt);
        }
        return certificates.trusted(chain) ? "Accept it" : "May warn, because it doesn't lead to a known certificate authority";
    }

    // ---- Another one ----

    private Div replaceBox() {
        final Upload upload = new Upload(UploadHandler.inMemory((meta, bytes) -> {
            files.put(meta.fileName(), bytes);
            judge();
        }));
        upload.setMaxFiles(MAX_FILES);
        upload.setMaxFileSize(MAX_FILE);
        upload.setDropLabel(new Span("Drop the certificate and its key here"));
        upload.addFileRemovedListener(e -> {
            files.remove(e.getFileName());
            judge();
        });
        upload.addFileRejectedListener(e -> showError(e.getErrorMessage()));
        upload.setWidthFull();
        verdict.removeAll();
        verdict.addClassName("certificate-verdict");
        return box("Replace it", new Paragraph("Add the new certificate with its full chain, and its private key. One file or several, "
                + "in any order, in PEM format (.pem, .crt, .cer, .key)."), upload, verdict);
    }

    /** Says what the chosen files are, and offers the button once they can be used. */
    private void judge() {
        verdict.removeAll();
        if (files.isEmpty()) {
            return;
        }
        final CertificateBundle bundle;
        try {
            bundle = CertificateBundle.read(files);
        } catch (UnusableException ex) {
            verdict.add(note(ex.getMessage()));
            return;
        }
        final X509Certificate c = bundle.certificate();
        verdict.add(fact("For", names(c)), fact("Issued by", CertificateFacts.issuer(c)),
                fact("Valid", "%s to %s".formatted(day(c.getNotBefore()), day(c.getNotAfter()))));
        final List<String> faults = certificates.faults(bundle);
        if (!faults.isEmpty()) {
            faults.forEach(f -> verdict.add(note(f)));
            return;
        }
        final Button replace = new Button("Replace the certificate");
        replace.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        replace.addClickListener(e -> change("The new certificate is in use.", by -> certificates.replace(bundle, by)));
        final List<String> doubts = certificates.doubts(bundle, openedAt.isEmpty() ? List.of() : List.of(openedAt), current);
        if (doubts.isEmpty()) {
            verdict.add(new Span("The key belongs to it, and browsers will accept it."));
        } else {
            doubts.forEach(d -> verdict.add(note(d)));
            final Checkbox anyway = new Checkbox("Use it anyway");
            replace.setEnabled(false);
            anyway.addValueChangeListener(e -> replace.setEnabled(e.getValue()));
            verdict.add(anyway);
        }
        verdict.add(replace, help("The farm keeps running. If the web server doesn't take the new one, the old one goes back by itself."));
    }

    private Div earlierBox(final Earlier earlier) {
        final String what = earlier.certificate().map(c -> "The one before was for %s, valid until %s.".formatted(names(c), day(c.getNotAfter())))
                .orElse("The one before is the web server's own, from the farm folder.");
        final Button back = new Button("Go back to it", e -> AppSettingsView.dialog("Go back to the earlier certificate?", "Go back", () -> {
            change("The earlier certificate is in use.", certificates::goBack);
            return true;
        }, new Paragraph(what + " The one in use now is kept, so you can switch again.")));
        return box("Earlier certificate", new Paragraph(what), back);
    }

    /** Not on the page's own thread: the web server needs a few seconds. */
    private void change(final String done, final Action action) {
        final UI ui = UI.getCurrent();
        final String by = user();
        final ProgressBar busy = new ProgressBar();
        busy.setIndeterminate(true);
        content.removeAll();
        content.add(box("Changing the certificate", new Paragraph("Waiting for the web server to use it. This takes a few seconds."), busy));
        ses.execute(() -> {
            String problem = null;
            try {
                action.run(by);
            } catch (UnusableException ex) {
                problem = ex.getMessage();
            } catch (IOException | RuntimeException ex) {
                Log.errorf(ex, "Certificate: %s", ex.getMessage());
                problem = "The certificate wasn't changed: " + ex.getMessage();
            }
            final String result = problem;
            ui.access(() -> {
                load();
                if (result == null) {
                    showNotification(done);
                } else {
                    showError(result);
                }
            });
        });
    }

    // ---- Parts ----

    private static Div box(final String title, final Component... parts) {
        final Div box = new Div(new H4(title));
        box.addClassNames("settings-group", "certificate-box");
        box.add(parts);
        return box;
    }

    private static Div fact(final String name, final String value) {
        final Span label = new Span(name);
        label.addClassName("setting-help");
        final Div row = new Div(label, new Span(value));
        row.addClassName("certificate-fact");
        return row;
    }

    private static Span note(final String text) {
        final Span note = new Span(text);
        note.addClassName("setting-note");
        return note;
    }

    private static Paragraph help(final String text) {
        final Paragraph p = new Paragraph(text);
        p.addClassName("setting-help");
        return p;
    }
}
