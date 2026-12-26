package com.dwinovo.numen.api.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class VigilTest {

    @Test
    void followNullIsIgnored() {
        Vigil vigil = new Vigil();
        assertDoesNotThrow(() -> vigil.follow(null));
    }
}
