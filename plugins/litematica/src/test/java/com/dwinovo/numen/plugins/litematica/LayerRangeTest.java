package com.dwinovo.numen.plugins.litematica;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LayerRangeTest {
    @Test void skipsLayersOutsideRequestedWorldHeights() {
        assertEquals(0, Layers.clippedIndex(Integer.MIN_VALUE, -72, 140));
        assertEquals(8, Layers.clippedIndex(-64, -72, 140));
        assertEquals(9, Layers.clippedIndex(-63, -72, 140));
        assertEquals(140, Layers.clippedIndex(1L + Integer.MAX_VALUE, -72, 140));
        assertEquals(0, Layers.clippedIndex(2, 50, 10));
    }

    @Test void projectionCountsUseFloorSectionsAndRejectConflictingOverlaps() {
        var a = new com.dwinovo.numen.api.sdk.BlockAt("a:stairs[facing=east]", new net.minecraft.core.BlockPos(-1,-1,-17));
        var b = new com.dwinovo.numen.api.sdk.BlockAt("a:stairs[facing=west]", new net.minecraft.core.BlockPos(0,0,0));
        var c = new com.dwinovo.numen.api.sdk.BlockAt("b:stairs", new net.minecraft.core.BlockPos(0,0,1));
        var bill = ProjectionBill.count(java.util.List.of(a, b, a, c));
        assertEquals(3, bill.cells());
        assertEquals(2, bill.sections().size());
        assertEquals(new net.minecraft.core.BlockPos(-16,-16,-32), bill.sections().get(0).corner());
        assertEquals(new LitematicaApi.Material("a:stairs", 2), bill.materials().get(0));
        assertEquals(new LitematicaApi.Material("b:stairs", 1), bill.materials().get(1));
        var conflict = new com.dwinovo.numen.api.sdk.BlockAt("a:stairs[facing=west]", a.pos());
        assertThrows(com.dwinovo.numen.script.ApiError.class, () -> ProjectionBill.count(java.util.List.of(a, conflict)));
        assertTrue(ProjectionBill.count(java.util.List.of()).sections().isEmpty());
    }

}
