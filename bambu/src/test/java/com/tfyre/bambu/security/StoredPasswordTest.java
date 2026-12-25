package com.tfyre.bambu.security;

import io.quarkus.elytron.security.common.BcryptUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoredPasswordTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "thirteen-char", // 13 characters: the library calls it a DES hash and can't read it
        "thirteenchars", // 13 letters: a DES hash it can read, that no password would match
        "_twenty-characters-x",
        "$1$",
        "$2a$short",
        "$money",
        "plain",
        ""})
    void plainTextIsNotTakenForAHash(final String password) {
        assertFalse(StoredPassword.isHash(password));
    }

    @Test
    void aBcryptHashIsOne() {
        assertTrue(StoredPassword.isHash(BcryptUtil.bcryptHash("thirteen-char")));
    }
}
