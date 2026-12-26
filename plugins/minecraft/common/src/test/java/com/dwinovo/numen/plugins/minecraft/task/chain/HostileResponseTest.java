package com.dwinovo.numen.plugins.minecraft.task.chain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HostileResponseTest {
    @Test void scalesToMaxHealthAndDoesNotInterruptASecondTime() {
        assertFalse(HostileResponse.ADAPTIVE.retreat(14.1f, 40, false));
        assertTrue(HostileResponse.ADAPTIVE.retreat(14, 40, false));
        assertFalse(HostileResponse.ADAPTIVE.retreat(1, 40, true));
        assertFalse(HostileResponse.ADAPTIVE.retreat(0, 20, false));
    }

    @Test void otherChoicesKeepTheirOwnBehavior() {
        assertFalse(HostileResponse.FIGHT.retreat(1, 20, false));
        assertFalse(HostileResponse.NOTHING.retreat(1, 20, false));
        assertTrue(HostileResponse.FLEE.retreat(20, 20, false));
        assertFalse(HostileResponse.FLEE.retreat(1, 20, true));
    }
}
