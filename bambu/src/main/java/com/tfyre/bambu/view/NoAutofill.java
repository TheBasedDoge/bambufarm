package com.tfyre.bambu.view;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.textfield.Autocomplete;
import com.vaadin.flow.component.textfield.TextField;

/**
 * Keeps browsers and password managers from typing into the settings pages. They look for a password field and put the
 * saved login into it and into a text field near it, whatever {@code autocomplete} says. On these pages that was the
 * search box, which then hid nearly every setting, and it could as well be a setting that gets saved.
 * <p>
 * So these pages have no password fields: a secret is a text field drawn as dots. And a field can't be written to until
 * someone clicks or tabs into it.
 */
final class NoAutofill {

    private static final String SECRET = "secret-input";

    private NoAutofill() {
    }

    static <T extends TextField> T protect(final T field) {
        field.setAutocomplete(Autocomplete.OFF);
        // The attributes are how 1Password, LastPass, Bitwarden and Dashlane are told to stay out
        field.addAttachListener(e -> field.getElement().executeJs("""
                const input = this.inputElement || this.querySelector('input');
                if (!input || input.dataset.formType) return;
                Object.entries({'data-form-type': 'other', 'data-1p-ignore': '', 'data-lpignore': 'true', 'data-bwignore': '',
                    'spellcheck': 'false', 'autocapitalize': 'none', 'autocorrect': 'off'}).forEach(([k, v]) => input.setAttribute(k, v));
                const open = () => { input.readOnly = !!this.readonly; };
                input.readOnly = true;
                this.addEventListener('pointerdown', open, true);
                this.addEventListener('focusin', open);
                input.addEventListener('blur', () => { input.readOnly = true; });
                """));
        return field;
    }

    /** What {@code PasswordField} would be, without being a password field to the browser. */
    static TextField secret() {
        final TextField field = protect(new TextField());
        field.addClassName(SECRET);
        final Button show = new Button(new Icon(VaadinIcon.EYE));
        show.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_ICON);
        show.getElement().setAttribute("aria-label", "Show what you typed");
        show.addClickListener(e -> {
            final boolean hidden = !field.hasClassName(SECRET);
            field.setClassName(SECRET, hidden);
            show.setIcon(new Icon(hidden ? VaadinIcon.EYE : VaadinIcon.EYE_SLASH));
            show.getElement().setAttribute("aria-label", hidden ? "Show what you typed" : "Hide what you typed");
        });
        field.setSuffixComponent(show);
        return field;
    }
}
