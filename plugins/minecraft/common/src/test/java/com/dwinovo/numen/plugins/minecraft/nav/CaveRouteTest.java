package com.dwinovo.numen.plugins.minecraft.nav;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CaveRouteTest {
    private static final BlockPos START = new BlockPos(0,-34,0);
    private static final BlockPos EXIT = START.east(16);
    private static boolean passage(BlockPos p) { return p.getZ() == 0 && p.getX() >= 0 && p.getX() <= 16; }

    @Test void torchesKeepSpacingAndActualWorldCoordinates() {
        var r = CaveRoute.plan("a", START, EXIT, null, CaveRouteTest::passage, p -> p.getX() != 1, 128);
        assertEquals("ready", r.status());
        assertEquals(17, r.path().size());
        assertEquals(START.east(), r.step().orElseThrow());
        assertEquals(List.of(2,9,16), r.lights().stream().map(l -> l.pos().getX()).toList());
        assertTrue(r.lights().stream().allMatch(l -> l.name().equals("minecraft:torch")));
        assertFalse(r.reused());
    }

    @Test void reusesOnlyVerifiedSuffixAndReevaluatesLightAndDimension() {
        var r = CaveRoute.plan("a", START, EXIT, null, CaveRouteTest::passage, p -> true, 128);
        var old = new CaveRoute.Trail("a", r.path());
        var again = CaveRoute.plan("a", START.east(2), EXIT, old, CaveRouteTest::passage, p -> false, 128);
        assertTrue(again.reused());
        assertEquals(15, again.checked());
        assertTrue(again.lights().isEmpty());
        assertFalse(CaveRoute.plan("b", START, EXIT, old, CaveRouteTest::passage, p -> true, 128).reused());
        assertFalse(CaveRoute.plan("a", START, START.east(), old, CaveRouteTest::passage, p -> true, 128).reused());
        var lost = CaveRoute.plan("a", START, EXIT, old, p -> passage(p) && p.getX()!=10, p -> true, 128);
        assertEquals("blocked", lost.status());
        assertFalse(lost.reused());
        assertTrue(lost.step().isEmpty());
        assertTrue(lost.lights().isEmpty());
    }

    @Test void avoidsUnsafeColumnsAndFindsAnActualDetour() {
        var r = CaveRoute.plan("a", START, EXIT, null, p -> passage(p) && p.getX()!=4
                || p.getZ()==1 && p.getX() >=3 && p.getX()<=5, p -> false, 128);
        assertEquals("ready",r.status());
        assertEquals(19,r.path().size());
        assertFalse(r.path().contains(START.east(4)));
        for (int i=1; i<r.path().size(); i++) assertEquals(1,r.path().get(i-1).distManhattan(r.path().get(i)));
    }

    @Test void noSpeculativeMotionWhenChecksRunOutOrHeightChanges() {
        var r = CaveRoute.plan("a", START, EXIT, null, p -> true, p -> true, 4);
        assertEquals("budget", r.status());
        assertEquals(4, r.checked());
        assertTrue(r.path().isEmpty());
        assertTrue(CaveRoute.plan("a", START, START, null,p -> true,p -> true,128).step().isEmpty());
        assertEquals("unsafe_start", CaveRoute.plan("a",START,EXIT,null,p->false,p->true,128).status());
        assertEquals("unsafe_exit", CaveRoute.plan("a",START,EXIT,null,START::equals,p->true,128).status());
        assertEquals("different_level", CaveRoute.plan("a",START,EXIT.below(),null,p->true,p->true,128).status());
        assertEquals("distant", CaveRoute.plan("a",START,new BlockPos(Integer.MIN_VALUE,-34,0),null,p->true,p->true,128).status());
    }
}
