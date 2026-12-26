package com.dwinovo.numen.plugins.minecraft.pathing.search;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SearchLoadTest {
    @Test void onlyDefersEarlyContinuationUnderLoad() {
        assertTrue(Searches.prefetch(0, 2, 40));
        assertFalse(Searches.prefetch(1, 2, 40));
        assertTrue(Searches.prefetch(10, 2, 12));
        assertTrue(Searches.prefetch(2, 4, 25));
        assertFalse(Searches.prefetch(3, 4, 25));
    }

    @Test void surveyShrinksAndRecoversWithPressure() {
        assertEquals(512, Searches.surveyLimit(1, 4));
        assertEquals(256, Searches.surveyLimit(2, 4));
        assertEquals(128, Searches.surveyLimit(12, 4));
        assertEquals(512, Searches.surveyLimit(0, 4));
    }
}
