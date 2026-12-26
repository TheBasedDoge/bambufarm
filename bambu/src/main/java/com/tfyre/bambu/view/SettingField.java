package com.tfyre.bambu.view;

import com.tfyre.bambu.FarmTimeZone;
import com.tfyre.bambu.settings.EnvSettingsService.Change;
import com.tfyre.bambu.settings.SettingsCatalog;
import com.tfyre.bambu.settings.SettingsCatalog.Kind;
import com.tfyre.bambu.settings.SettingsCatalog.Setting;
import com.vaadin.flow.component.AbstractField;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ItemLabelGenerator;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One line of a settings page: name, explanation and the right kind of input for one option. An empty input means
 * "not in the file", so the default applies. A saved secret never reaches the browser; the input only says there is
 * one.
 */
final class SettingField extends Div {

    private static final String UNSET = "";

    private final Setting setting;
    private final String key;
    private final String saved;
    private final boolean secret;
    private final boolean fixed;
    private final AbstractField<?, String> input;
    private boolean removed;

    /**
     * @param key     full name in the file; the setting's own is relative inside a printer or a user
     * @param saved   the value in the file, null when there is none
     * @param fixedBy where a value that wins over the file is set, null when nothing does
     * @param now     the value the app runs with, shown when it's fixed or stands in for a default. Never a secret.
     */
    SettingField(final Setting setting, final String key, final String saved, final String fixedBy, final String now,
            final Runnable changed) {
        this.setting = setting;
        this.key = key;
        this.saved = saved;
        this.secret = setting.secret() || SettingsCatalog.isSecret(key, saved);
        this.fixed = fixedBy != null;
        this.input = createInput(now);
        addClassName("setting-row");

        final Span label = new Span(setting.label());
        label.addClassName("setting-label");
        final Div text = new Div(label);
        text.addClassName("setting-text");
        if (!setting.help().isEmpty()) {
            final Span help = new Span(setting.help());
            help.addClassName("setting-help");
            text.add(help);
        }
        final Span name = new Span(key);
        name.addClassName("setting-key");
        text.add(name);
        if (fixed) {
            final Span note = new Span("Set by %s, which wins over this page.".formatted(fixedBy));
            note.addClassName("setting-fixed");
            text.add(note);
        }

        final Component component = (Component) input;
        component.addClassName("setting-input");
        component.getElement().setAttribute("aria-label", setting.label());
        input.addValueChangeListener(e -> {
            if (e.isFromClient()) {
                removed = false;
                changed.run();
            }
        });
        add(text, component);
        if (secret && saved != null && !setting.required() && !fixed) {
            add(removeButton(changed));
        }
    }

    private Button removeButton(final Runnable changed) {
        final Button result = new Button("Remove");
        result.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        result.getElement().setAttribute("aria-label", "Remove " + setting.label());
        result.addClickListener(e -> {
            removed = true;
            input.setValue("");
            ((TextField) input).setPlaceholder("Will be removed when you save");
            changed.run();
        });
        return result;
    }

    private AbstractField<?, String> createInput(final String now) {
        final AbstractField<?, String> result;
        if (secret) {
            final TextField field = NoAutofill.secret();
            field.setPlaceholder(saved == null && !fixed ? "Not set" : "Saved, hidden");
            field.setValueChangeMode(ValueChangeMode.LAZY);
            result = field;
        } else if (setting.kind() == Kind.TOGGLE || setting.kind() == Kind.CHOICE) {
            result = createSelect(now);
        } else if (setting.kind() == Kind.TIME_ZONE) {
            result = createZones(now);
        } else {
            final TextField field = NoAutofill.protect(new TextField());
            final String fallback = setting.defaultValue() != null ? setting.defaultValue() : now;
            field.setPlaceholder(fallback == null ? setting.required() ? "Required" : "Not set" : "Default: " + fallback);
            field.setValueChangeMode(ValueChangeMode.LAZY);
            field.setValue(Objects.requireNonNullElse(fixed ? now : saved, ""));
            result = field;
        }
        result.setReadOnly(fixed);
        return result;
    }

    /** Hundreds of them, so it filters as you type. */
    private ComboBox<String> createZones(final String now) {
        final String value = fixed ? now : saved;
        final List<String> items = new ArrayList<>(FarmTimeZone.choices());
        if (value != null && !value.isBlank() && !items.contains(value.strip())) {
            items.add(value.strip());
        }
        final ComboBox<String> box = new ComboBox<>();
        box.setItems(items);
        box.setClearButtonVisible(!fixed);
        box.setPlaceholder(saved == null ? "Now: " + ZoneId.systemDefault() : "Not set");
        if (value != null && !value.isBlank()) {
            box.setValue(value.strip());
        }
        return box;
    }

    private Select<String> createSelect(final String now) {
        final Select<String> select = new Select<>();
        final List<String> items = new ArrayList<>();
        if (!setting.required()) {
            items.add(UNSET);
        }
        items.addAll(setting.kind() == Kind.TOGGLE ? List.of("true", "false") : setting.choices());
        final String value = normal(fixed ? now : saved);
        if (value != null && !items.contains(value)) {
            items.add(value); // a ${...} reference, or something only the file's author can explain
        }
        final String fallback = setting.defaultValue() != null ? setting.defaultValue() : now;
        select.setItems(items);
        select.setItemLabelGenerator(v -> !UNSET.equals(v) ? word(v) : fallback == null ? "Not set" : "Default (%s)".formatted(word(normal(fallback))));
        if (value != null || !setting.required()) {
            select.setValue(value == null ? UNSET : value);
        }
        return select;
    }

    /** {@code yes}, {@code on}, {@code 1}: the file may say true in several ways, the list says it in one. */
    private String normal(final String value) {
        if (value == null) {
            return null;
        }
        final String v = value.strip().toLowerCase();
        if (setting.kind() != Kind.TOGGLE) {
            return setting.choices().contains(v) ? v : value;
        }
        return switch (v) {
            case "true", "yes", "on", "1", "y", "t" -> "true";
            case "false", "no", "off", "0", "n", "f" -> "false";
            default -> value;
        };
    }

    private String word(final String value) {
        if (setting.kind() != Kind.TOGGLE) {
            return value;
        }
        return "true".equals(value) ? "On" : "false".equals(value) ? "Off" : value;
    }

    /** Other words for the choices of a list; the empty choice comes as "". */
    @SuppressWarnings("unchecked")
    void setLabels(final ItemLabelGenerator<String> labels) {
        ((Select<String>) input).setItemLabelGenerator(labels);
    }

    /** What saving should do with this option; empty when it was left alone. */
    Optional<Change> change() {
        if (fixed) {
            return Optional.empty();
        }
        final String value = current();
        if (secret) {
            return removed ? Optional.of(Change.remove(key)) : value.isEmpty() ? Optional.empty() : Optional.of(new Change(key, value, true));
        }
        final String before = setting.kind() == Kind.TOGGLE || setting.kind() == Kind.CHOICE ? normal(saved) : saved;
        if (value.equals(before == null ? "" : before.strip())) {
            return Optional.empty();
        }
        return Optional.of(value.isEmpty() ? Change.remove(key) : Change.set(key, value));
    }

    /** A required option that would end up without a value. */
    boolean missing() {
        return setting.required() && !fixed && current().isEmpty() && !(secret && saved != null);
    }

    String current() {
        return input.getValue() == null ? "" : input.getValue().strip();
    }

    void setCurrent(final String value) {
        input.setValue(value);
    }

    void onChange(final Runnable listener) {
        input.addValueChangeListener(e -> listener.run());
    }

    Setting setting() {
        return setting;
    }

    boolean matches(final String search) {
        return (setting.label() + " " + setting.help() + " " + key).toLowerCase().contains(search);
    }
}
