package com.dwinovo.numen.plugins.ysm;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelSearchTest {
    @Test void pagesKeepExactIdsAndIgnoreCase() {
        var ids = new java.util.ArrayList<String>();
        for (int i = 0; i < 34; i++) ids.add("ALEX/" + i);
        ids.add("ALEX/2");
        ids.add("other");
        var first = YsmApi.page(ids, " alex ", 0);
        var second = YsmApi.page(ids, "Alex", first.next().orElseThrow());
        assertEquals(34, first.total());
        assertEquals(32, first.models().size());
        assertEquals(2, second.models().size());
        assertTrue(second.next().isEmpty());
        assertTrue(java.util.Collections.disjoint(first.models(), second.models()));
        assertTrue(first.models().get(0).startsWith("ALEX/"));
        assertTrue(YsmApi.page(ids, "alex", Integer.MAX_VALUE).models().isEmpty());
    }

    @Test void widthsMatchWithoutRewritingTheOriginalId() {
        var ids = java.util.List.of("ＡＢＣ/雪", "abc/雪", "ＡＢＣ/雪", "blue");
        assertEquals(2, YsmApi.page(ids, " abc ", 0).total());
        assertTrue(YsmApi.page(ids, "ａｂｃ", 0).models().contains("ＡＢＣ/雪"));
        assertEquals(3, YsmApi.page(ids, "", 0).models().size());
    }

}
