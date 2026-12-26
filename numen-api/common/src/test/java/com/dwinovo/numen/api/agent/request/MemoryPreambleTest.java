package com.dwinovo.numen.api.agent.request;

import com.dwinovo.numen.api.agent.loop.LoopEvent;
import com.dwinovo.numen.api.agent.memory.MemoryShelf;
import com.dwinovo.numen.api.agent.memory.NoteBook;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MemoryPreambleTest {
    final NoteBook book = new NoteBook(new MemoryShelf(), () -> 3);
    final MemoryPreamble view = new MemoryPreamble(book);

    @Test void changeOnlyOneHeaderAndApplyDeletionBeforeLookingAgain() {
        for (int i=0; i<8; i++) book.write("gate-"+i, "Station "+i, "world", "PRIVATE");
        assertEquals(book.formatXml(),view.next());
        assertEquals("",view.next());
        book.write("gate-0", "Station 0", "world", "NEW BODY");
        assertTrue(view.next().isEmpty());
        book.write("gate-0", "Supplies delivered", "event", "PRIVATE");
        book.forget("gate-5");
        String diff=view.next();
        assertTrue(diff.contains("delta=\"true\"") && diff.contains("removed=\"gate-5\""));
        assertTrue(diff.contains("gate-0 | D3 event | Supplies delivered"));
        assertFalse(diff.contains("Station") || diff.contains("PRIVATE"));
        assertTrue(view.next().isEmpty());
        for (var boundary:LoopEvent.Boundary.values()) {
            view.on(new LoopEvent.TranscriptBoundary(boundary));
            assertEquals(book.formatXml(),view.next());
        }
        book.clear();
        String cleared=view.next();
        assertTrue(cleared.contains("count=\"0/50\"") && !cleared.contains("gate-"));
        assertTrue(view.next().isEmpty());
    }

    @Test void fullRefreshIsSmallerAfterMassRemoval() {
        for (int i=0; i<20; i++) book.write("gate-"+i, "Station "+i, "world", "PRIVATE");
        view.next();
        for (int i=0; i<19; i++) book.forget("gate-"+i);
        assertEquals(book.formatXml(),view.next());
        book.clear();
        book.write("new-gate", "Station 2", "world", "PRIVATE");
        assertEquals(book.formatXml(),view.next());
    }
}
