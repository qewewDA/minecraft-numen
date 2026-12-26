package com.dwinovo.numen.api.client.screen.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RegionPickerTest {
    @Test
    void scaledCoordinatesIncludeEachTouchedPixelInEitherDirection() {
        var expected = new RegionPicker.Bounds(20, 10, 101, 91);
        assertEquals(expected, RegionPicker.bounds(10, 5, 60.5, 50.5, 100, 100, 200, 200));
        assertEquals(expected, RegionPicker.bounds(60.5, 50.5, 10, 5, 100, 100, 200, 200));
        assertEquals(new RegionPicker.Bounds(0, 0, 301, 203),
                RegionPicker.bounds(200, 300, -3, -5, 100, 100, 301, 203));
    }

    @Test
    void clicksInvalidAndOutsideDragsAreIgnored() {
        assertNull(RegionPicker.bounds(2, 8, 2, 8, 10, 10, 30, 30));
        assertNull(RegionPicker.bounds(3, 4, 8, 4, 10, 10, 30, 30));
        assertNull(RegionPicker.bounds(20, 30, 16, 18, 10, 10, 30, 30));
        assertNull(RegionPicker.bounds(2, 3, Double.NaN, 9, 10, 10, 10, 10));
        assertNull(RegionPicker.bounds(2, 3, 8, 9, 0, 10, 10, 10));
    }
}
