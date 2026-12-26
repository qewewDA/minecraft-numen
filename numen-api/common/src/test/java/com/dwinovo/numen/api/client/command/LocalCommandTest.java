package com.dwinovo.numen.api.client.command;

import net.minecraft.client.resources.language.NumenTestLanguage;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalCommandTest {
    @Test void suggestSupplyOnlyForKnownDeficits() {
        assertEquals(4, LocalReport.shortage(true, 3, 1, 8));
        assertEquals(0, LocalReport.shortage(false, -1, 1, 8));
        assertEquals(0, LocalReport.shortage(true, 7, 2, 8));
    }

    @BeforeAll static void english() { NumenTestLanguage.install(); }

    @Test void directCommandsAreLocalAndExplicit() {
        assertInstanceOf(PartnerCommand.class, ChatCommands.find(null, "pal"));
        assertInstanceOf(LocalCommand.class, ChatCommands.find(null, "local"));
        assertEquals(LocalCommand.Action.FOLLOW, LocalCommand.parse("跟随").action());
        assertEquals(LocalCommand.Action.STOP, LocalCommand.parse("stop").action());
        assertEquals(LocalCommand.Action.REFRESH, LocalCommand.parse("刷新").action());
        var request = LocalCommand.parse("取物 minecraft:bread 3 9 70 -7");
        assertEquals("minecraft:bread", request.item());
        assertEquals(3, request.count());
        assertEquals(new BlockPos(9, 70, -7), request.chest());
    }

    @Test void noImplicitTargetOrArbitraryScript() {
        for (String input : List.of("", "stop other", "follow x", "take bread 2 1 2 3",
                "take minecraft:stone 1", "take mod:tag 0 0 65 1", "take minecraft:bread 65 1 2 3",
                "take mod:stone');foo() 8 1 2 3", "take mod:w 1 30000000 2 3",
                "take mod:w 1 1 2 2147483648", "take mod:w 1 1 2 3 now")) {
            assertNull(LocalCommand.parse(input), input);
        }
    }

    @Test void snapshotUsesActualCountsProjectsAndUnverifiedStock() {
        var point = Map.of("x", 30, "y", 64, "z", -40);
        var order = Map.of("name", "gate", "item", "iron_ingot", "count", 32, "products",
                List.of("helmet", "chest", "leggings", "boots"), "made", 4, "put", 8, "surplus", 8,
                "finished", true, "next", false, "chest", point);
        var route = Map.of("item", "bread", "pos", point, "checked", false, "available", -1, "carried", 2, "keep", 4);
        var project = Map.of("name", "Bridge", "completed", 32, "total", 65, "workers", 2);
        var raw = Map.of("orders", List.of(order), "stock", List.of(route), "projects", List.of(project),
                "duties", List.of(Map.of("work", "wall", "worker", "Ember"), Map.of("work", "gate", "worker", "Moon")));
        var report = LocalReport.read(raw, "world", new BlockPos(0, 64, 0), new BlockPos(-3, 80, 0), 5000L);
        var note = report.note(0, 8200L);
        assertEquals(2, report.pages());
        for (String value : List.of("8/8", "4/4", "32/65", "Ember", "unverified", "←", "↗", "50", "3 s")) {
            assertTrue(note.contains(value), note);
        }
        assertTrue(report.note(1, 9000L).contains("Moon"));
        assertEquals(40, report.radius());
        assertEquals(3, report.markers().size());
        assertEquals(0.75, report.markers().get(1).x());
        assertEquals(-1.0, report.markers().get(1).z());
    }

    @Test void emptyLuaTablesAreNotFakeRows() {
        var zero = Map.of("orders", Map.of(), "stock", Map.of(), "projects", Map.of(), "duties", Map.of());
        var report = LocalReport.read(zero, "world", BlockPos.ZERO, BlockPos.ZERO, 5000L);
        assertTrue(report.lines().isEmpty());
        assertTrue(report.note(0, 4000L).contains("0 s"));
        assertEquals(8, report.radius());
    }
}
