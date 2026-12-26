package com.dwinovo.numen.api.task;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DutyBoardTest {
    private static final UUID OWNER = new UUID(1, 2), ONE = new UUID(3, 4), TWO = new UUID(5, 6);
    private static final String HOME = "minecraft:overworld", OTHER = "minecraft:the_nether";
    private final DutyBoard board = new DutyBoard();

    @Test
    void renewalIsExplicitAndDoesNotStealOrSilentlyReplaceWork() {
        var old = board.claim(OWNER, ONE, HOME, " 门楼 ", 0);
        assertEquals(old, board.claim(OWNER, TWO, HOME, "门楼", 1100));
        assertEquals(1200, old.expires());
        assertThrows(IllegalStateException.class, () -> board.claim(OWNER, ONE, HOME, "北墙", 1100));
        assertFalse(board.release(OWNER, TWO, HOME, "门楼", 1100));
        assertFalse(board.release(OWNER, ONE, OTHER, "门楼", 1100));
        assertFalse(board.release(TWO, ONE, HOME, "门楼", 1100));
        var next = board.claim(OWNER, ONE, HOME, "门楼", 1150);
        assertEquals(2350, next.expires());
        assertEquals(next, board.claim(OWNER, TWO, HOME, "门楼", 2349));
        assertEquals(TWO, board.claim(OWNER, TWO, HOME, "门楼", 2350).worker());
        assertFalse(board.release(OWNER, ONE, HOME, "门楼", 2350));
        assertTrue(board.release(OWNER, TWO, HOME, "门楼", 2350));
        assertTrue(board.active(OWNER, HOME, 2350).isEmpty());
    }

    @Test
    void worldsOwnersDimensionsAndDistinctQuantitiesRemainIndependent() {
        board.claim(OWNER, ONE, HOME, "16 铁", 10);
        assertEquals(TWO, board.claim(OWNER, TWO, HOME, "32 铁", 10).worker());
        var third = new UUID(11, 20);
        assertEquals(third, board.claim(OWNER, third, OTHER, "16 铁", 10).worker());
        var fourth = new UUID(12, 21);
        assertEquals(fourth, board.claim(third, fourth, HOME, "16 铁", 10).worker());
        assertEquals(2, board.active(OWNER, HOME, 10).size());
        assertTrue(new DutyBoard().active(OWNER, HOME, 10).isEmpty());
        board.forget(ONE);
        assertEquals(1, board.active(OWNER, HOME, 10).size());
    }

    @Test
    void previousDimensionLeaseKeepsCompanionBusyUntilExpiry() {
        board.claim(OWNER, ONE, HOME, "gate", 10);
        assertTrue(board.active(OWNER, OTHER, 11).isEmpty());
        assertTrue(board.occupied(ONE, 11));
        assertFalse(board.occupied(TWO, 11));
        assertThrows(IllegalStateException.class, () -> board.claim(OWNER, ONE, OTHER, "gate", 11));
        assertFalse(board.occupied(ONE, 1210));
        assertEquals(OTHER, board.claim(OWNER, ONE, OTHER, "gate", 1210).dimension());
        board.forget(ONE);
        assertFalse(board.occupied(ONE, 1211));
    }

    @Test
    void namesAreBoundedAndCanonicallyEquivalent() {
        for (String s : new String[]{" ", "a\nb", "a".repeat(65)}) {
            assertThrows(IllegalArgumentException.class, () -> board.claim(OWNER, ONE, HOME, s, 100));
        }
        var t = board.claim(OWNER, ONE, HOME, "e\u0301", 100);
        assertEquals(t, board.claim(OWNER, TWO, HOME, "é", 120));
    }

    @Test
    void simultaneousRequestsAgreeOnOneOwner() throws Exception {
        var threads = Executors.newFixedThreadPool(4);
        try {
            var results = IntStream.range(1, 26).mapToObj(i -> threads.submit(
                    () -> board.claim(OWNER, new UUID(91, i), HOME, "田", 20))).toList();
            var first = results.get(0).get();
            for (Future<DutyBoard.Ticket> result : results) assertEquals(first, result.get());
            assertEquals(java.util.List.of(first), board.active(OWNER, HOME, 20));
        } finally {
            threads.shutdownNow();
        }
    }
}
