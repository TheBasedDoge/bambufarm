package com.tfyre.bambu.view;

import com.tfyre.bambu.MainLayout;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.BambuConst.PrinterModel;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.CameraRelayService;
import com.tfyre.bambu.security.SecurityUtils;
import com.tfyre.bambu.settings.EnvSettingsService;
import com.tfyre.bambu.settings.EnvSettingsService.Change;
import com.tfyre.bambu.settings.EnvSettingsService.Restart;
import com.tfyre.bambu.settings.EnvSettingsService.SettingsException;
import com.tfyre.bambu.settings.EnvSettingsService.Snapshot;
import com.tfyre.bambu.settings.SettingsCatalog;
import com.tfyre.bambu.settings.SettingsCatalog.Setting;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import io.quarkus.logging.Log;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Settings → Printers: add, edit and remove the printers in the {@code .env} file. */
@Route(value = "printer-settings", layout = MainLayout.class)
@PageTitle("Printers")
@RolesAllowed({ SystemRoles.ROLE_ADMIN })
public class PrinterSettingsView extends VerticalLayout implements NotificationHelper {

    /** The ones a printer can't do without, or that people look for first; the rest are folded away by subject. */
    private static final Set<String> MAIN = Set.of("name", "model", "ip", "device-id", "access-code", "enabled");
    private static final Set<String> PRINTING = Set.of("use-ams", "timelapse", "bed-levelling", "flow-calibration", "vibration-calibration");
    private static final Set<String> RTSP_MODELS = Set.of("x1c", "x1e", "h2d");
    private static final String MODEL = "model";
    private static final String BOUNCY_CASTLE = "bambu.use-bouncy-castle";
    private static final String LIVE_VIEW_URL = "bambu.live-view-url";
    /** Where the farm's own web server passes the relay's video on: see docker/bambu-liveview/reverse-proxy.conf. */
    private static final String RELAY_VIDEO = "/_camerastream/";

    @Inject
    EnvSettingsService settings;
    @Inject
    BambuPrinters printers;
    @Inject
    CameraRelayService relay;

    private Snapshot snapshot;
    private RestartPanel restart;
    private final Div list = new Div();

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        removeAll();
        addClassName("settings-page");
        restart = new RestartPanel(settings, printers, user());
        final Button add = new Button("Add a printer", new Icon(VaadinIcon.PLUS), e -> edit(null));
        add.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        list.addClassName("settings-group-body");
        add(PageTabs.SETTINGS.create(), new H3("Printers"), restart, list, add);
        load();
    }

    private static String user() {
        return SecurityUtils.getPrincipal().map(java.security.Principal::getName).orElse("unknown");
    }

    private void load() {
        list.removeAll();
        try {
            snapshot = settings.read();
        } catch (IOException ex) {
            showError("The settings file can't be read: " + ex.getMessage());
            Log.errorf(ex, "Settings: %s", ex.getMessage());
            return;
        }
        final List<String> ids = SettingsCatalog.ids(snapshot.file(), SettingsCatalog.PRINTERS);
        if (ids.isEmpty()) {
            list.add(new Paragraph("No printers yet."));
        }
        ids.forEach(id -> list.add(row(id)));
    }

    private Optional<String> saved(final String id, final String option) {
        return snapshot.file().get(key(id, option));
    }

    private static String key(final String id, final String option) {
        return SettingsCatalog.PRINTERS + id + "." + option;
    }

    private String nameOf(final String id) {
        return saved(id, "name").orElse(id);
    }

    /** The model in the file. "unknown" there means the same as none: the app takes what the printer reports. */
    private Optional<String> savedModel(final String id) {
        return saved(id, MODEL).map(m -> m.strip().toLowerCase()).filter(m -> !m.isEmpty() && !m.equals(PrinterModel.UNKNOWN.getModel()));
    }

    /** What the printer itself says it is; empty until it has connected, or when the file now has another printer under this id. */
    private Optional<String> reportedModel(final String id) {
        return printers.getPrintersDetail().stream()
                .filter(d -> d.id().equals(id) && saved(id, "device-id").filter(d.config().deviceId()::equals).isPresent())
                .findFirst().flatMap(d -> d.printer().getReportedModel()).map(PrinterModel::getModel);
    }

    private static String modelLabel(final String model) {
        return model.equals(PrinterModel.A1MINI.getModel()) ? "A1 mini" : model.toUpperCase();
    }

    private String modelFact(final String id) {
        final Optional<String> reported = reportedModel(id).map(PrinterSettingsView::modelLabel);
        return savedModel(id).map(PrinterSettingsView::modelLabel)
                .map(m -> reported.filter(r -> !r.equals(m)).map(r -> "%s (reports %s)".formatted(m, r)).orElse(m))
                .orElseGet(() -> reported.map(r -> r + " (automatic)").orElse("Model: automatic, once it connects"));
    }

    private Div row(final String id) {
        final Span label = new Span(nameOf(id));
        label.addClassName("setting-label");
        final List<String> facts = new ArrayList<>();
        facts.add(modelFact(id));
        saved(id, "ip").ifPresent(facts::add);
        saved(id, "device-id").ifPresent(facts::add);
        if (saved(id, "enabled").filter("false"::equalsIgnoreCase).isPresent()) {
            facts.add("not used");
        }
        final Span help = new Span(String.join(" · ", facts));
        help.addClassName("setting-help");
        final Div text = new Div(label, help);
        text.addClassName("setting-text");
        if (relay.isOn()) {
            relay.status(id).ifPresent(s -> {
                final Span camera = new Span(s.good() ? "Camera relay: " + s.text() : s.text());
                camera.addClassName(s.good() ? "setting-help" : "setting-fixed");
                text.add(camera);
            });
        }
        final Button edit = new Button("Edit", e -> edit(id));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL);
        final Button remove = new Button("Remove", e -> AppSettingsView.dialog("Remove " + nameOf(id) + "?", "Remove", () -> save(
                snapshot.file().entries().keySet().stream().filter(k -> k.startsWith(SettingsCatalog.PRINTERS + id + ".")).map(Change::remove).toList()),
                new Paragraph("The app forgets this printer after the next restart, and jobs in its queue won't print. Its history stays. "
                        + "To leave it out for a while, turn off Use this printer instead.")));
        remove.addThemeVariants(ButtonVariant.LUMO_SMALL);
        final Div actions = new Div(edit, remove);
        actions.addClassName("setting-actions");
        final Div result = new Div(text, actions);
        result.addClassName("setting-row");
        return result;
    }

    private String nextId() {
        final List<String> ids = SettingsCatalog.ids(snapshot.file(), SettingsCatalog.PRINTERS);
        int n = ids.size() + 1;
        while (ids.stream().anyMatch(("printer" + n)::equalsIgnoreCase)) {
            n++;
        }
        // No dash or underscore: the id is also the camera relay's path name, which stops at the first underscore
        return "printer" + n;
    }

    private void edit(final String existing) {
        final String id = existing == null ? nextId() : existing;
        final Map<String, SettingField> inputs = new LinkedHashMap<>();
        final Div main = new Div();
        final Div printing = new Div();
        final Div camera = new Div();
        final Div plug = new Div();
        final Div connection = new Div();
        final Optional<String> reported = existing == null ? Optional.empty() : reportedModel(id);
        final Paragraph differs = new Paragraph();
        differs.addClassName("setting-help");
        for (final Setting option : SettingsCatalog.PRINTER) {
            final boolean isModel = option.key().equals(MODEL);
            final Setting s = isModel ? withoutUnknown(option) : option;
            final String key = key(id, s.key());
            final SettingField field = new SettingField(s, key, (isModel ? savedModel(id) : saved(id, s.key())).orElse(null), settings.fixedBy(key).orElse(null),
                    s.secret() ? null : settings.valueOutsideFile(key).orElse(null), () -> { });
            if (isModel) {
                field.setLabels(m -> !m.isEmpty() ? modelLabel(m) : existing == null ? "Choose a model"
                        : reported.map(r -> "Automatic (%s)".formatted(modelLabel(r))).orElse("Automatic, once it connects"));
            }
            inputs.put(s.key(), field);
            (MAIN.contains(s.key()) ? main : PRINTING.contains(s.key()) ? printing : s.key().startsWith("stream.") ? camera
                    : s.key().startsWith("tasmota") ? plug : connection).add(field);
            if (isModel) {
                main.add(differs);
            }
        }

        final Paragraph rtsp = new Paragraph();
        rtsp.addClassName("setting-note");
        // Left on automatic, it's what the printer reports
        final Supplier<String> model = () -> inputs.get(MODEL).current().isEmpty() ? reported.orElse("") : inputs.get(MODEL).current();
        final Runnable modelNote = () -> {
            differs.setVisible(reported.isPresent() && !model.get().equals(reported.get()));
            differs.setText("The printer reports itself as %s. That's fine for a converted printer: the app goes by the model chosen here."
                    .formatted(reported.map(PrinterSettingsView::modelLabel).orElse("")));
            final boolean needed = RTSP_MODELS.contains(model.get());
            rtsp.setVisible(needed);
            rtsp.setText(settings.restartMode() == Restart.LAUNCHER
                    ? "This model's camera and SD card need two more options. They are turned on for you: live video, and SD card access for X1 and H2 printers."
                    : relay.isOn()
                    ? "This model's camera comes through the camera relay. The app adds it there by itself after the restart. On the printer, LAN Mode Liveview must be on."
                    : "This model's camera comes through the camera relay, which has its own list: add \"%s\" to printers.list next to compose.yml, run ./build-printers-env.sh, then docker compose up -d. This page can't do that part."
                            .formatted(id));
        };
        inputs.get(MODEL).onChange(() -> {
            modelNote.run();
            if (existing == null) {
                inputs.get("stream.live-view").setCurrent(RTSP_MODELS.contains(model.get()) ? "true" : "");
            }
        });
        modelNote.run();
        main.add(rtsp);

        AppSettingsView.dialog(existing == null ? "Add a printer" : "Edit " + nameOf(id), "Save", () -> {
            final Optional<SettingField> missing = inputs.values().stream().filter(SettingField::missing).findFirst();
            if (missing.isPresent()) {
                showError(missing.get().setting().label() + " is required.");
                return false;
            }
            if (existing == null && inputs.get(MODEL).current().isEmpty()) {
                showError("Pick the printer's model.");
                return false;
            }
            final List<Change> changes = new ArrayList<>(inputs.values().stream().flatMap(f -> f.change().stream()).toList());
            if (changes.isEmpty()) {
                return true;
            }
            if (RTSP_MODELS.contains(model.get()) && snapshot.file().get(BOUNCY_CASTLE).isEmpty()) {
                changes.add(Change.set(BOUNCY_CASTLE, "true"));
            }
            if (relay.isOn() && "true".equals(inputs.get("stream.live-view").current()) && inputs.get("stream.url").current().isEmpty()
                    && snapshot.file().get(LIVE_VIEW_URL).isEmpty() && settings.valueOutsideFile(LIVE_VIEW_URL).isEmpty()) {
                changes.add(Change.set(LIVE_VIEW_URL, RELAY_VIDEO));
            }
            final String name = inputs.get("name").current().isEmpty() ? id : inputs.get("name").current();
            if (existing == null || name.equals(nameOf(id))) {
                return save(changes);
            }
            AppSettingsView.dialog("Rename %s to %s?".formatted(nameOf(id), name), "Rename", () -> save(changes),
                    new Paragraph("The app keeps history, print hours, queued jobs and automation choices under a printer's name. "
                            + "They stay with the old name, so %s starts without them.".formatted(name)));
            return true;
        }, main, new Details("Print choices", printing), new Details("Camera", camera), new Details("Smart plug", plug),
                new Details("Connection details", connection));
    }

    /** Leaving the model on automatic already says "unknown", so the list doesn't offer it as a model. */
    private static Setting withoutUnknown(final Setting s) {
        return new Setting(s.key(), s.kind(), null, s.required(),
                s.choices().stream().filter(c -> !c.equals(PrinterModel.UNKNOWN.getModel())).toList(), s.group(), s.label(), s.help());
    }

    private boolean save(final Collection<Change> changes) {
        try {
            settings.save(snapshot, changes, user());
        } catch (SettingsException ex) {
            showError(ex.getMessage());
            return false;
        } catch (IOException ex) {
            showError("The settings file can't be written: " + ex.getMessage());
            Log.errorf(ex, "Settings: %s", ex.getMessage());
            return false;
        }
        showNotification("Saved");
        load();
        restart.refresh();
        return true;
    }
}
