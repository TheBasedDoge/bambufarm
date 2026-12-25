package com.tfyre.bambu.printer;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Reads the address the browser ended up on after a shop's sign-in, pasted by hand because this app has no https
 * address the shop could send the browser back to ({@code bambu.etsy.paste-sign-in}, {@code bambu.ebay.paste-sign-in}).
 * <p>
 * The address holds a sign-in code, so it must never be logged, and no message here repeats any of it.
 *
 * @param problem what to tell the user; empty when {@code state} and {@code code} are both there
 */
public record SignInAddress(String state, String code, Optional<String> problem) {

    public static SignInAddress parse(final String pasted) {
        final String text = pasted == null ? "" : pasted.strip();
        if (text.isEmpty()) {
            return problem("Paste the address first.");
        }
        final int fragment = text.indexOf('#');
        final String address = fragment < 0 ? text : text.substring(0, fragment);
        final String query = address.substring(address.indexOf('?') + 1);
        try {
            if (param(query, "error").isPresent()) {
                return problem("The sign-in was declined or didn't finish. Open the sign-in page and try again.");
            }
            final Optional<String> state = param(query, "state");
            final Optional<String> code = param(query, "code");
            if (state.isEmpty() || code.isEmpty()) {
                return problem("There is no sign-in code in that address. Allow access first, then copy the whole "
                        + "address of the page you end up on.");
            }
            return new SignInAddress(state.get(), code.get(), Optional.empty());
        } catch (IllegalArgumentException ex) {
            return problem("That address is damaged. Copy it again, all of it.");
        }
    }

    private static Optional<String> param(final String query, final String name) {
        for (final String pair : query.split("&")) {
            if (pair.startsWith(name + "=")) {
                return Optional.of(URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8))
                        .filter(v -> !v.isBlank());
            }
        }
        return Optional.empty();
    }

    private static SignInAddress problem(final String message) {
        return new SignInAddress(null, null, Optional.of(message));
    }

    /** Leaves the code out, so an accidental log line can't hold it. */
    @Override
    public String toString() {
        return "SignInAddress[" + problem.orElse("ok") + "]";
    }
}
