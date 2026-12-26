package com.dwinovo.numen.api.client.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CareAlertsTest {
    @Test void companionInTroubleInterruptsOrdinaryNoticesWithoutHidingPlayerHealth() {
        var alerts = new CareAlerts();
        assertEquals("numen.care.danger", alerts.next(20, 20, 20, true, false));
        assertEquals("numen.care.partner", alerts.next(20, 20, 20, true, true));
        assertNull(alerts.next(20, 20, 20, true, true));
        assertEquals("numen.care.health", alerts.next(4, 20, 20, true, true));
    }

    @Test
    void returningAfterAnAbsenceClearsBothDuplicateSuppressionAndCooldown() {
        var alerts = new CareAlerts();
        assertEquals("numen.care.danger", alerts.next(20, 20, 20, true));
        assertNull(alerts.next(20, 20, 20, true));
        alerts.reset();
        assertEquals("numen.care.danger", alerts.next(20, 20, 20, true));
        alerts.reset();
        assertEquals("numen.care.hunger", alerts.next(20, 20, 6, false));
    }

    @Test
    void urgentHealthCanInterruptOrdinaryNoticesButContinuingDangerDoesNotSpam() {
        var alerts = new CareAlerts();
        assertNull(alerts.next(20, 20, 20, false));
        assertEquals("numen.care.hunger", alerts.next(18, 20, 6, false));
        assertNull(alerts.next(18, 20, 6, true));
        assertEquals("numen.care.health", alerts.next(6, 20, 6, true));
        for (int i = 0; i < 80; i++) assertNull(alerts.next(6, 20, 6, true));
        assertEquals("numen.care.danger", alerts.next(20, 20, 6, true));
        alerts.reset();
        assertEquals("numen.care.health", alerts.next(13, 40, 15, false));
    }
}
