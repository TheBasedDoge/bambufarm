package com.tfyre.bambu.security;

import org.wildfly.security.password.util.ModularCrypt;

import java.security.spec.InvalidKeySpecException;

/** Tells a hashed password in .env from one written there as plain text. */
public final class StoredPassword {

    private StoredPassword() {
    }

    /**
     * Only the "$..." forms count, such as bcrypt's {@code $2a$}. The library also takes any text of 13 characters
     * for an old DES hash, and any that starts with an underscore for a BSD one: someone with such a password
     * in plain text could never sign in.
     */
    public static boolean isHash(final String stored) {
        if (!stored.startsWith("$") || ModularCrypt.identifyAlgorithm(stored.toCharArray()) == null) {
            return false;
        }
        try {
            ModularCrypt.decode(stored);
            return true;
        } catch (InvalidKeySpecException | RuntimeException ex) {
            return false; // looks like one, but nothing could be checked against it
        }
    }
}
