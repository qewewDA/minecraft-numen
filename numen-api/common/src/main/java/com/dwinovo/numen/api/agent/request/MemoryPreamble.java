package com.dwinovo.numen.api.agent.request;

import com.dwinovo.numen.api.agent.loop.LoopEvent;
import com.dwinovo.numen.api.agent.memory.NoteBook;

import java.util.List;

/**
 * 同伴每次只看一份索引。新会话、压缩、切换记录后按完整索引起步，之后写过的只带变化的行。
 * 保存的是上次实际贴到历史里的索引头，不缓存正文。切换记录时不会引用已被总结的旧行。
 */
public final class MemoryPreamble {
    private final NoteBook notes;
    private List<NoteBook.Header> previous = List.of();
    private int revisionInHistory = -1;

    public MemoryPreamble(NoteBook notes) {
        this.notes = notes;
    }

    public String next() {
        synchronized (notes) {
            int revision = notes.revision();
            if (revision == revisionInHistory) return "";
            List<NoteBook.Header> current = notes.index();
            String update = NoteBook.updateXml(previous, current);
            previous = current;
            revisionInHistory = revision;
            return update;
        }
    }

    public void on(LoopEvent event) {
        if (event instanceof LoopEvent.TranscriptBoundary) {
            synchronized (notes) {
                revisionInHistory = -1;
                previous = List.of();
            }
        }
    }
}
