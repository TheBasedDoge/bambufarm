package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.SignInAddress;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.AnchorTarget;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.ListItem;
import com.vaadin.flow.component.html.OrderedList;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.textfield.TextField;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Connecting a shop when this app has no https address: the shop opens in its own tab, and the address that tab
 * ends on is pasted back here. The code in it goes through the same checks as a normal sign-in.
 */
class PasteSignIn extends Div {

    private final Anchor open = new Anchor();
    private final TextField address = new TextField("Address of the page you end up on");
    private final Span problem = new Span();
    private final Supplier<Optional<String>> newLink;

    /**
     * @param landing what the last page looks like, so nobody takes it for a failure
     * @param newLink a fresh sign-in link; each one works once
     * @param finish  takes state and code, returns an error message or empty when connected
     */
    PasteSignIn(final String shop, final String landing, final Supplier<Optional<String>> newLink,
            final BiFunction<String, String, Optional<String>> finish, final Runnable connected) {
        this.newLink = newLink;
        final Button openButton = new Button("Open " + shop + " sign-in", new Icon(VaadinIcon.EXTERNAL_LINK));
        openButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        open.add(openButton);
        open.setTarget(AnchorTarget.BLANK);
        open.getElement().setAttribute("rel", "noopener noreferrer");
        renewLink();

        address.setWidthFull();
        address.setMaxWidth("40em");
        address.getElement().setAttribute("autocomplete", "off");
        problem.getStyle().setColor("var(--lumo-error-text-color)");
        problem.setVisible(false);

        final Button connect = new Button("Connect", new Icon(VaadinIcon.SIGN_IN));
        connect.setDisableOnClick(true);
        connect.addClickListener(e -> {
            try {
                final SignInAddress pasted = SignInAddress.parse(address.getValue());
                if (pasted.problem().isPresent()) {
                    show(pasted.problem().get());
                    return;
                }
                address.clear();
                final Optional<String> failure = finish.apply(pasted.state(), pasted.code());
                if (failure.isPresent()) {
                    renewLink();
                    show(failure.get() + " Start again from step 1.");
                    return;
                }
                connected.run();
            } finally {
                connect.setEnabled(true);
            }
        });

        add(new OrderedList(
                new ListItem(open),
                new ListItem("Sign in and allow access. " + landing),
                new ListItem("Copy that page's whole address from the address bar, paste it here within a few minutes "
                        + "and press Connect.")),
                address, new Div(connect), problem);
    }

    private void renewLink() {
        newLink.get().ifPresent(open::setHref);
    }

    private void show(final String message) {
        problem.setText(message);
        problem.setVisible(true);
    }
}
