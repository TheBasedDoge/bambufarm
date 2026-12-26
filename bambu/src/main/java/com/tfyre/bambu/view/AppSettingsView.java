package com.tfyre.bambu.view;

import com.tfyre.bambu.ClearConfidenceConverter;
import com.tfyre.bambu.MainLayout;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.security.StoredPassword;
import com.tfyre.bambu.printer.BambuConst;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.security.RememberMeService;
import com.tfyre.bambu.security.SecurityUtils;
import com.tfyre.bambu.settings.EnvSettingsService;
import com.tfyre.bambu.settings.EnvSettingsService.Backup;
import com.tfyre.bambu.settings.EnvSettingsService.Change;
import com.tfyre.bambu.settings.EnvSettingsService.SettingsException;
import com.tfyre.bambu.settings.EnvSettingsService.Snapshot;
import com.tfyre.bambu.settings.SettingsCatalog;
import com.tfyre.bambu.settings.SettingsCatalog.Group;
import com.tfyre.bambu.settings.SettingsCatalog.Kind;
import com.tfyre.bambu.settings.SettingsCatalog.Setting;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import io.quarkus.elytron.security.common.BcryptUtil;
import io.quarkus.logging.Log;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Settings → App settings: everything in the {@code .env} file except the printers, which have their own tab. The
 * options come from {@link SettingsCatalog}, so one added to the app's config appears here by itself.
 */
@Route(value = "app-settings", layout = MainLayout.class)
@PageTitle("App settings")
@RolesAllowed({ SystemRoles.ROLE_ADMIN })
public class AppSettingsView extends VerticalLayout implements NotificationHelper {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm:ss a");
    private static final String AUTO_LOGIN = "bambu.auto-login";
    /** In the browser tab, so the open folds are also there after a reload or a restart of the app. */
    private static final String OPEN_KEY = "bambufarm-settings-open";

    @Inject
    EnvSettingsService settings;
    @Inject
    BambuPrinters printers;
    @Inject
    RememberMeService rememberMe;

    /**
     * The options of one fold. Their inputs are made when it's first opened or searched: there are over a hundred, and
     * making them all made the page slow to open.
     */
    private final class SettingGroup {

        private final Div body;
        private Supplier<List<SettingField>> source;
        private List<SettingField> list = List.of();

        private SettingGroup(final Div body, final Supplier<List<SettingField>> source) {
            this.body = body;
            this.source = source;
        }

        private List<SettingField> fields() {
            if (source != null) {
                list = source.get();
                source = null;
                for (int i = 0; i < list.size(); i++) {
                    body.addComponentAtIndex(i, list.get(i));
                }
            }
            return list;
        }
    }

    private Snapshot snapshot;
    private RestartPanel restart;
    private final List<SettingField> fields = new ArrayList<>();
    private final Map<Details, SettingGroup> groups = new LinkedHashMap<>();
    /** Titles of the folds the user has open. Only their own clicks change it, so nothing else closes a fold on them. */
    private final Set<String> open = new LinkedHashSet<>();
    private final Div lowConfidence = new Div();
    private final Div groupList = new Div();
    private final Div users = new Div();
    private final Div presets = new Div();
    private final Div versions = new Div();
    private final TextField search = NoAutofill.protect(new TextField());
    private final Div saveBar = new Div();
    private final Span saveText = new Span();

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        removeAll();
        addClassName("settings-page");
        restart = new RestartPanel(settings, printers, user());

        final Paragraph intro = new Paragraph("Everything the app reads from its settings file (%s). Changes are checked before they are saved."
                .formatted(settings.path()));
        intro.addClassName("setting-help");
        search.setPlaceholder("Find a setting");
        search.getElement().setAttribute("aria-label", "Find a setting");
        search.setPrefixComponent(new Icon(VaadinIcon.SEARCH));
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.addClassName("settings-search");
        if (search.getValue().isEmpty()) {
            search.addValueChangeListener(e -> filter());
        }
        groupList.addClassName("settings-groups");

        final Button save = new Button("Save", e -> saveFields());
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveBar.removeAll();
        saveBar.addClassName("settings-save-bar");
        saveBar.add(saveText, new Button("Discard", e -> load()), save);

        add(PageTabs.SETTINGS.create(), new H3("App settings"), intro, restart, lowConfidence, search, groupList, saveBar);
        load();
        getElement().executeJs("return sessionStorage.getItem($0) || ''", OPEN_KEY).then(String.class, titles -> {
            titles.lines().forEach(open::add);
            filter();
        });
    }

    private static String user() {
        return SecurityUtils.getPrincipal().map(java.security.Principal::getName).orElse("unknown");
    }

    /** Reads the file and builds the page from it; unsaved input is dropped. */
    private void load() {
        fields.clear();
        groups.clear();
        groupList.removeAll();
        try {
            snapshot = settings.read();
        } catch (IOException ex) {
            showError("The settings file can't be read: " + ex.getMessage());
            Log.errorf(ex, "Settings: %s", ex.getMessage());
            return;
        }
        for (final Group group : Group.values()) {
            addGroup(group.label(), () -> Stream.concat(SettingsCatalog.APP.stream(), SettingsCatalog.SERVER.stream())
                    .filter(s -> s.group() == group && !s.key().equals(AUTO_LOGIN)).map(s -> field(s, s.key())).toList(),
                    group == Group.PRINTING ? List.of(presets) : List.of());
        }
        addGroup("Users and login", () -> List.of(field(SettingsCatalog.find(AUTO_LOGIN).orElseThrow(), AUTO_LOGIN)), List.of(users));
        addOther();
        addGroup("Earlier versions", List::of, List.of(versions));
        refreshLists();
        filter();
        changed();
    }

    private SettingField field(final Setting s, final String key) {
        final String fixedBy = settings.fixedBy(key).orElse(null);
        final Optional<String> saved = snapshot.file().get(key);
        final String outside = s.secret() ? null : settings.valueOutsideFile(key).filter(v -> !SettingsCatalog.isSecret(key, v)).orElse(null);
        final SettingField result = new SettingField(s, key, saved.orElse(null), fixedBy, outside, this::changed);
        fields.add(result);
        return result;
    }

    private void addGroup(final String title, final Supplier<List<SettingField>> source, final List<Component> more) {
        final Div body = new Div();
        body.addClassName("settings-group-body");
        more.forEach(body::add);
        final Details details = new Details(title, body);
        details.addClassName("settings-group");
        details.setWidthFull();
        final SettingGroup group = new SettingGroup(body, source);
        details.addOpenedChangeListener(e -> {
            if (e.isOpened()) {
                group.fields();
            }
            if (e.isFromClient() && (e.isOpened() ? open.add(title) : open.remove(title))) {
                getElement().executeJs("sessionStorage.setItem($0, $1)", OPEN_KEY, String.join("\n", open));
            }
        });
        groups.put(details, group);
        groupList.add(details);
    }

    /** Lines of the file no option here stands for: another library's, or left over from an older version. */
    private void addOther() {
        final Supplier<List<SettingField>> list = () -> snapshot.file().entries().keySet().stream()
                .filter(k -> !known(k))
                .map(k -> field(new Setting(k, SettingsCatalog.isSecret(k, null) ? Kind.SECRET : Kind.TEXT, null, false,
                        List.of(), null, k, k.startsWith("bambu.") ? "This version of the app doesn't use it. Empty it to take it out of the file." : ""), k)).toList();
        final Button add = new Button("Add another setting", new Icon(VaadinIcon.PLUS), e -> addOtherDialog());
        addGroup("Other lines in the file", list, List.of(add));
    }

    private static boolean known(final String key) {
        return SettingsCatalog.find(key).isPresent() || SettingsCatalog.isPreheat(key)
                || Stream.concat(SettingsCatalog.APP.stream(), SettingsCatalog.SERVER.stream())
                        .anyMatch(s -> EnvSettingsService.sameKey(key, s.key()));
    }

    private void filter() {
        final String text = search.getValue().strip().toLowerCase();
        groups.forEach((details, group) -> {
            final List<SettingField> list = text.isEmpty() ? group.list : group.fields();
            list.forEach(f -> f.setVisible(text.isEmpty() || f.matches(text)));
            final boolean named = details.getSummaryText().toLowerCase().contains(text);
            if (named) {
                list.forEach(f -> f.setVisible(true));
            }
            final boolean any = text.isEmpty() || named || list.stream().anyMatch(Component::isVisible);
            details.setVisible(any);
            details.setOpened(text.isEmpty() ? open.contains(details.getSummaryText()) : any);
        });
    }

    private List<Change> changes() {
        return fields.stream().flatMap(f -> f.change().stream()).toList();
    }

    private void changed() {
        final int count = changes().size();
        saveBar.setVisible(count > 0);
        saveText.setText(count == 1 ? "1 unsaved change" : count + " unsaved changes");
    }

    private void saveFields() {
        final Optional<String> confidence = changes().stream().filter(c -> c.key().equals(SettingsCatalog.CLEAR_CONFIDENCE))
                .flatMap(c -> Optional.ofNullable(c.value()).stream()).findFirst();
        confirmLowConfidence(confidence, () -> {
            if (save(changes())) {
                load();
            }
        });
    }

    /** Runs the action, but asks first when it would let a print start on a bed the AI is less than 90% sure about. */
    private void confirmLowConfidence(final Optional<String> value, final Runnable action) {
        if (value.filter(ClearConfidenceWarning::isLow).isEmpty()) {
            action.run();
            return;
        }
        final Checkbox understood = new Checkbox("I understand that a print can start on top of a part");
        dialog("Lower the bed check to %s%%?".formatted(value.get()), "Save anyway", () -> {
            if (!understood.getValue()) {
                showError("Tick the box to save this, or press Cancel.");
                return false;
            }
            action.run();
            return true;
        }, new ClearConfidenceWarning("Below %d%%, a print could start on top of a part that is still on the bed. That can ruin both prints and damage the printer."
                .formatted(ClearConfidenceConverter.SAFE)), understood);
    }

    /** Saves and reads the file again. Input waiting elsewhere on the page stays as it is. */
    private boolean save(final Collection<Change> changes) {
        try {
            settings.save(snapshot, changes, user());
            snapshot = settings.read();
        } catch (SettingsException ex) {
            showError(ex.getMessage());
            return false;
        } catch (IOException ex) {
            showError("The settings file can't be written: " + ex.getMessage());
            Log.errorf(ex, "Settings: %s", ex.getMessage());
            return false;
        }
        showNotification("Saved");
        restart.refresh();
        refreshLists();
        return true;
    }

    private void refreshLists() {
        lowConfidence.removeAll();
        ClearConfidenceWarning.of(snapshot.file().get(SettingsCatalog.CLEAR_CONFIDENCE)).ifPresent(lowConfidence::add);
        showUsers();
        showPresets();
        showVersions();
    }

    private static Div row(final String title, final String detail, final Component... actions) {
        final Span label = new Span(title);
        label.addClassName("setting-label");
        final Span help = new Span(detail);
        help.addClassName("setting-help");
        final Div text = new Div(label, help);
        text.addClassName("setting-text");
        final Div buttons = new Div(actions);
        buttons.addClassName("setting-actions");
        final Div result = new Div(text, buttons);
        result.addClassName("setting-row");
        return result;
    }

    private static Button small(final String text, final Runnable action) {
        final Button result = new Button(text, e -> action.run());
        result.addThemeVariants(ButtonVariant.LUMO_SMALL);
        return result;
    }

    /** A dialog whose button closes it only when the action says so. */
    static Dialog dialog(final String title, final String action, final java.util.function.BooleanSupplier run, final Component... content) {
        final Dialog dialog = new Dialog(content);
        dialog.setHeaderTitle(title);
        dialog.setWidth("640px");
        dialog.setMaxWidth("96vw");
        dialog.setCloseOnOutsideClick(false);
        final Button ok = new Button(action, e -> {
            if (run.getAsBoolean()) {
                dialog.close();
            }
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.getFooter().add(new Button("Cancel", e -> dialog.close()), ok);
        dialog.open();
        return dialog;
    }

    // ---- Users ----

    private void showUsers() {
        users.removeAll();
        for (final String id : SettingsCatalog.ids(snapshot.file(), SettingsCatalog.USERS)) {
            final String prefix = SettingsCatalog.USERS + id + ".";
            final boolean plain = snapshot.file().get(prefix + "password").filter(p -> !StoredPassword.isHash(p)).isPresent();
            users.add(row(bare(id), snapshot.file().get(prefix + "role").orElse("no role")
                    + (plain ? ". The password is stored as plain text; set it again here to store it scrambled." : ""),
                    small("Edit", () -> editUser(id)),
                    small("Remove", () -> dialog("Remove " + bare(id) + "?", "Remove", () -> removeUser(id),
                            new Paragraph("They can't sign in after the next restart.")))));
        }
        users.add(new Button("Add a user", new Icon(VaadinIcon.PLUS), e -> editUser(null)));
    }

    private static String bare(final String id) {
        return id.replace("\"", "");
    }

    private boolean removeUser(final String id) {
        final boolean saved = save(snapshot.file().entries().keySet().stream()
                .filter(k -> k.startsWith(SettingsCatalog.USERS + id + ".")).map(Change::remove).toList());
        if (saved) {
            rememberMe.removeTokensForUser(bare(id));
        }
        return saved;
    }

    private void editUser(final String id) {
        final TextField name = NoAutofill.protect(new TextField("User name"));
        name.setWidthFull();
        final Div body = new Div();
        if (id != null) {
            name.setValue(bare(id));
            name.setReadOnly(true);
        }
        body.add(name);
        final Map<String, SettingField> inputs = new LinkedHashMap<>();
        for (final Setting s : SettingsCatalog.USER) {
            final String key = SettingsCatalog.USERS + (id == null ? "new" : id) + "." + s.key();
            final SettingField f = new SettingField(s, key, id == null ? null : snapshot.file().get(key).orElse(null), null, null, () -> { });
            inputs.put(s.key(), f);
            body.add(f);
        }
        dialog(id == null ? "Add a user" : "Edit " + bare(id), "Save", () -> {
            final String user = id == null ? name.getValue().strip().toLowerCase() : id;
            if (id == null && (!user.matches("[a-z0-9_-]+") || SettingsCatalog.ids(snapshot.file(), SettingsCatalog.USERS).stream()
                    .anyMatch(u -> bare(u).equalsIgnoreCase(user)))) {
                showError(user.matches("[a-z0-9_-]+") ? "There is already a user with that name." : "A user name can have letters, digits, - and _.");
                return false;
            }
            final Optional<SettingField> missing = inputs.values().stream().filter(SettingField::missing).findFirst();
            if (missing.isPresent()) {
                showError(missing.get().setting().label() + " is required.");
                return false;
            }
            final String password = inputs.get("password").current();
            final List<Change> changes = new ArrayList<>();
            inputs.forEach((option, f) -> f.change().ifPresent(c -> changes.add(new Change(SettingsCatalog.USERS + user + "." + option,
                    option.equals("password") ? BcryptUtil.bcryptHash(password) : c.value(), c.literal()))));
            if (changes.isEmpty()) {
                return true;
            }
            final boolean saved = save(changes);
            if (saved && !password.isEmpty()) {
                // Devices that chose "remember me" got in with the old password
                rememberMe.removeTokensForUser(bare(user));
            }
            return saved;
        }, body);
    }

    // ---- Preheat presets ----

    private record Preset(TextField name, IntegerField bed, IntegerField nozzle) {

        boolean valid() {
            return !name.isEmpty() && valid(bed) && valid(nozzle);
        }

        private static boolean valid(final IntegerField f) {
            return f.getValue() != null && f.getValue() >= 0 && !f.isInvalid();
        }
    }

    private void showPresets() {
        presets.removeAll();
        final long count = snapshot.file().entries().keySet().stream().filter(k -> SettingsCatalog.isPreheat(k) && k.endsWith(".name")).count();
        presets.add(row("Preheat presets", count == 0 ? "The built-in ones: Off, PLA and ABS." : count + " of your own.", small("Edit", this::editPresets)));
    }

    private void editPresets() {
        final List<Preset> list = new ArrayList<>();
        final Div rows = new Div();
        final Map<String, String> entries = snapshot.file().entries();
        final List<String> names = entries.keySet().stream().filter(k -> SettingsCatalog.isPreheat(k) && k.endsWith(".name"))
                .sorted(java.util.Comparator.comparingInt(AppSettingsView::presetIndex)).toList();
        if (names.isEmpty()) {
            BambuConst.PREHEAT.forEach(t -> addPreset(rows, list, t.name(), t.bed(), t.nozzle()));
        }
        names.forEach(k -> {
            final String prefix = k.substring(0, k.length() - "name".length());
            addPreset(rows, list, entries.get(k), whole(entries.get(prefix + "bed")), whole(entries.get(prefix + "nozzle")));
        });
        final Button add = new Button("Add a preset", new Icon(VaadinIcon.PLUS), e -> addPreset(rows, list, "", null, null));
        final Paragraph help = new Paragraph("Shown in a printer's preheat menu, in this order. With none left, the built-in ones come back.");
        help.addClassName("setting-help");
        dialog("Preheat presets", "Save", () -> {
            if (!list.stream().allMatch(Preset::valid)) {
                showError("Every preset needs a name and two temperatures.");
                return false;
            }
            final List<Change> changes = new ArrayList<>();
            entries.keySet().stream().filter(SettingsCatalog::isPreheat).filter(k -> presetIndex(k) >= list.size()).forEach(k -> changes.add(Change.remove(k)));
            for (int i = 0; i < list.size(); i++) {
                final String prefix = "%s[%d].".formatted(SettingsCatalog.PREHEAT, i);
                changes.add(Change.set(prefix + "name", list.get(i).name().getValue().strip()));
                changes.add(Change.set(prefix + "bed", String.valueOf(list.get(i).bed().getValue())));
                changes.add(Change.set(prefix + "nozzle", String.valueOf(list.get(i).nozzle().getValue())));
            }
            return save(changes);
        }, help, rows, add);
    }

    private static int presetIndex(final String key) {
        return Optional.ofNullable(whole(key.replaceAll("^.*\\[(\\d+)].*$", "$1"))).orElse(0);
    }

    private static Integer whole(final String value) {
        try {
            return value == null ? null : Integer.valueOf(value.strip());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static void addPreset(final Div rows, final List<Preset> list, final String name, final Integer bed, final Integer nozzle) {
        final Preset preset = new Preset(NoAutofill.protect(new TextField("Name")), new IntegerField("Bed °C"), new IntegerField("Nozzle °C"));
        preset.name().setValue(name == null ? "" : name);
        preset.bed().setValue(bed);
        preset.bed().setMin(0);
        preset.bed().setMax(120);
        preset.nozzle().setValue(nozzle);
        preset.nozzle().setMin(0);
        preset.nozzle().setMax(350);
        final Div row = new Div(preset.name(), preset.bed(), preset.nozzle());
        row.addClassName("preset-row");
        row.add(small("Remove", () -> {
            list.remove(preset);
            rows.remove(row);
        }));
        list.add(preset);
        rows.add(row);
    }

    // ---- Anything else ----

    private void addOtherDialog() {
        final TextField key = NoAutofill.protect(new TextField("Setting"));
        key.setPlaceholder("quarkus.log.level");
        key.setWidthFull();
        final TextField value = NoAutofill.protect(new TextField("Value"));
        value.setWidthFull();
        dialog("Add another setting", "Save", () -> {
            final String k = key.getValue().strip();
            if (!k.matches("[A-Za-z][A-Za-z0-9_.\"\\[\\]-]*") || value.getValue().isBlank()) {
                showError("Enter the setting's full name, and a value.");
                return false;
            }
            if (snapshot.file().get(k).isPresent() || known(k)) {
                showError("That setting is already on this page or the Printers page.");
                return false;
            }
            if (!changes().isEmpty()) {
                showError("Save or discard your other changes first.");
                return false;
            }
            final boolean saved = save(List.of(Change.set(k, value.getValue().strip())));
            if (saved) {
                load();
            }
            return saved;
        }, new Paragraph("For web server and log options that aren't listed. The app can only check that the file is still readable, "
                + "not that the option exists."), key, value);
    }

    // ---- Earlier versions ----

    private void showVersions() {
        versions.removeAll();
        final List<Backup> backups;
        try {
            backups = settings.backups();
        } catch (IOException ex) {
            versions.add(new Span("They can't be listed: " + ex.getMessage()));
            return;
        }
        if (backups.isEmpty()) {
            versions.add(new Span("Each save keeps a copy of the file it replaced. There are none yet."));
        }
        backups.forEach(b -> versions.add(row("Replaced " + WHEN.format(b.time()), "", small("Go back to this", () -> dialog(
                "Go back to this version?", "Go back", () -> askRestore(b),
                new Paragraph("Every setting, printer and user goes back to how it was before " + WHEN.format(b.time())
                        + ". The current file is kept as another version."))))));
    }

    private boolean askRestore(final Backup backup) {
        try {
            confirmLowConfidence(settings.valueIn(backup, SettingsCatalog.CLEAR_CONFIDENCE), () -> restore(backup));
            return true;
        } catch (IOException ex) {
            showError("That version can't be read: " + ex.getMessage());
            return false;
        }
    }

    private boolean restore(final Backup backup) {
        try {
            settings.restore(snapshot, backup, user());
        } catch (SettingsException ex) {
            showError(ex.getMessage());
            return false;
        } catch (IOException ex) {
            showError("The settings file can't be written: " + ex.getMessage());
            Log.errorf(ex, "Settings: %s", ex.getMessage());
            return false;
        }
        load();
        restart.refresh();
        showNotification("Restored");
        return true;
    }
}
