package com.tfyre.bambu;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.annotations.QuarkusMain;
import org.apache.camel.quarkus.main.CamelMainApplication;

/**
 * Starts the app, after what has to be in place before Quarkus itself.
 * <p>
 * It must run Camel's application: that is what Quarkus runs when an app has no main class of its own, and it opens the
 * connections to the printers. A plain {@code Quarkus.run(args)} starts everything except those, without an error.
 */
@QuarkusMain
public class Main {

    public static void main(final String... args) {
        FarmTimeZone.apply();
        Quarkus.run(CamelMainApplication.class, args);
    }
}
