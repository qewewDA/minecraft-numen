package com.dwinovo.numen.plugins.tlm;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelNamesTest {
    @Test void searchIgnoresFormattingAndFullWidthLatinButKeepsTheChineseName() {
        assertEquals("abc灵梦", ModelNames.key("　§aＡＢＣ§r灵梦 "));
        assertEquals("", ModelNames.key(null));
        assertEquals("", ModelNames.key("§7"));
    }

    @Test void pagedNamesKeepResourceIdsAndHandleMissingLabels() {
        var entries = new java.util.ArrayList<SkinApi.Model>();
        for (int i = 0; i < 33; i++) entries.add(new SkinApi.Model("pack:"+i, null, null));
        entries.add(entries.get(0));
        var page = ModelNames.page(entries, 0);
        assertEquals(33, page.total());
        assertEquals(32, page.models().size());
        assertEquals("pack:0", page.models().get(0).name());
        assertEquals("", page.models().get(0).pack());
        var rest = ModelNames.page(entries, page.next().orElseThrow());
        assertEquals(1, rest.models().size());
        assertTrue(rest.next().isEmpty());
        assertTrue(ModelNames.page(entries, Integer.MAX_VALUE).models().isEmpty());
    }

}
