package com.tfyre.bambu.security;

/** Test access to the package-private token check. */
public final class DesktopFeedServletAccess {

    private DesktopFeedServletAccess() {
    }

    public static boolean allowed(final String header, final String token) {
        return DesktopFeedServlet.allowed(header, token);
    }
}
