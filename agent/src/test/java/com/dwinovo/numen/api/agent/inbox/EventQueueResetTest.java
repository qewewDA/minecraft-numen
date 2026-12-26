package com.dwinovo.numen.api.agent.inbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventQueueResetTest {

    private static EventQueue.Entry entry(long seq, String text) {
        return new EventQueue.Entry(EventTypes.QUERY, text, 1000L + seq, false, null, seq, null);
    }

    private static List<Long> seqs(EventQueue queue) {
        return queue.entries().stream().map(EventQueue.Entry::seq).toList();
    }

    @Test
    void emptySnapshotWithPositiveLastSeqClearsConsumedEntriesAndKeepsNewerOnes() {
        EventQueue queue = new EventQueue();
        queue.accept(entry(0L, "local-zero"));
        queue.accept(entry(3L, "consumed-3"));
        queue.accept(entry(5L, "consumed-5"));
        queue.accept(entry(6L, "arrived-6"));

        queue.reset(List.of(), 5L);

        assertEquals(List.of(6L), seqs(queue));
    }

    @Test
    void partialConsumptionWithLastSeqUsesMaxWatermark() {
        EventQueue queue = new EventQueue();
        queue.accept(entry(7L, "old-7"));
        queue.accept(entry(8L, "still-8"));
        queue.accept(entry(9L, "consumed-9"));
        queue.accept(entry(10L, "consumed-10"));
        queue.accept(entry(11L, "new-11"));

        queue.reset(List.of(entry(8L, "still-8")), 10L);

        assertEquals(List.of(8L, 11L), seqs(queue));
    }

    @Test
    void negativeLastSeqCompatibilityBranches() {
        EventQueue emptyReset = new EventQueue();
        emptyReset.accept(entry(0L, "local-zero"));
        emptyReset.accept(entry(2L, "old-2"));
        emptyReset.accept(entry(9L, "old-9"));
        emptyReset.reset(List.of(), -1L);
        assertTrue(emptyReset.isEmpty());

        EventQueue oneArgEmptyReset = new EventQueue();
        oneArgEmptyReset.accept(entry(4L, "old-4"));
        oneArgEmptyReset.reset(List.of());
        assertTrue(oneArgEmptyReset.isEmpty());

        EventQueue nonEmptyReset = new EventQueue();
        nonEmptyReset.accept(entry(3L, "old-3"));
        nonEmptyReset.accept(entry(5L, "same-5"));
        nonEmptyReset.accept(entry(6L, "newer-6"));
        nonEmptyReset.reset(List.of(entry(5L, "same-5")), -1L);
        assertEquals(List.of(5L, 6L), seqs(nonEmptyReset));
    }

    @Test
    void retainsOnlyEntriesStrictlyAfterWatermarkWhenSnapshotExceedsLastSeq() {
        EventQueue queue = new EventQueue();
        queue.accept(entry(4L, "old-4"));
        queue.accept(entry(6L, "old-6"));
        queue.accept(entry(8L, "snap-8"));
        queue.accept(entry(9L, "new-9"));

        queue.reset(List.of(entry(8L, "snap-8")), 5L);

        assertEquals(List.of(8L, 9L), seqs(queue));
    }
}
