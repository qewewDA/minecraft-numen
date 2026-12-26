package com.dwinovo.numen.plugins.minecraft.script;

import com.dwinovo.numen.api.script.Modules;
import com.dwinovo.numen.api.sdk.ApiRegistry;
import com.dwinovo.numen.plugins.minecraft.NumenApiFixture;
import com.dwinovo.numen.script.ScriptRun;
import com.dwinovo.numen.script.lua.LuaEngine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** 随模组发布的模块函数也按注解核对实参:错在调用的那一行,说是哪个形参(#176)。 */
class ShippedModulesTest {

    @BeforeAll
    static void install() {
        NumenApiFixture.install();
    }

    @Test
    void smeltWithItsArgumentsInTheWrongPlacesSaysWhichParameter() {
        ScriptRun.Done done = assertInstanceOf(ScriptRun.Done.class, new LuaEngine().start("t",
                "minecraft.smelt(\"minecraft:raw_iron\", {fuel = \"minecraft:coal\"})",
                ApiRegistry.catalog(Modules.factory()), new ArrayList<String>()::add).start());
        assertFalse(done.ok());
        assertEquals("bad_argument", done.failure().get("kind"));
        assertEquals("bad argument #1 'furnace' (Pos|Block expected, got string)\n"
                + "usage: minecraft.smelt(furnace, item, count, opts)", done.failure().get("message"));
    }

    private static ScriptRun.Done chores(String expression, Object... replies) {
        ScriptRun run = new LuaEngine().start("t", expression, ApiRegistry.catalog(Modules.factory()), s -> {});
        try {
            ScriptRun.Step step = run.start();
            for (int i = 0; i < replies.length; i += 2) {
                var call = assertInstanceOf(ScriptRun.Call.class, step);
                assertEquals(replies[i], call.function());
                step = run.resume(ScriptRun.Result.ok(replies[i+1]));
            }
            return assertInstanceOf(ScriptRun.Done.class, step);
        } finally {
            run.close();
        }
    }

    private static final String CHORE = "local r = minecraft.idle_chores('minecraft:overworld', ";
    private static final String FIELD = "{cells={{name='minecraft:wheat',pos={x=2,y=3,z=4}}},plant=true}";
    private static final Map<String, Object> FREE = Map.of("programs", List.of("current"));
    private static final Map<String, Object> HERE = Map.of("dimension", "minecraft:overworld");
    private static final Map<String, Object> WELL = Map.of("hp",20,"max_hp",20,"hunger",20);

    @Test
    void idleChoresDoNotReplaceWorkOrActAcrossDimensions() {
        String code = CHORE + "{stock=true}) return r.stopped";
        assertEquals("busy", chores(code, "numen.tasks", Map.of("task_id","t1")).value());
        assertEquals("busy", chores(code, "numen.tasks", Map.of("programs",List.of("a","b"))).value());
        assertEquals("different dimension", chores(code, "numen.tasks", FREE,
                "minecraft.world", Map.of("dimension","minecraft:the_nether")).value());
        assertEquals("need rest", chores(code, "numen.tasks", FREE, "minecraft.world", HERE,
                "minecraft.self", Map.of("hp",8,"max_hp",20,"hunger",20)).value());
        assertEquals("hostiles", chores(code, "numen.tasks", FREE, "minecraft.world", HERE,
                "minecraft.self", WELL, "minecraft.entities", List.of("zombie")).value());
    }

    @Test
    void emptyFarmlandIsSownAndCheckedOnlyWithPlainSeeds() {
        String code = CHORE + FIELD + ") return r.planted .. '/' .. r.skipped";
        var soil = Map.of("name","minecraft:farmland","in_reach",true);
        var air = Map.of("is_air",true,"in_reach",true);
        var normal = Map.of("item","minecraft:wheat_seeds","count",2,"kind","plain");
        assertEquals("1/0", chores(code, "numen.tasks", FREE, "minecraft.world", HERE, "minecraft.self", WELL,
                "minecraft.entities", List.of(), "minecraft.block", soil, "minecraft.block", air,
                "minecraft.items", List.of(normal), "minecraft.plain_kind","plain", "minecraft.use_block",null,
                "minecraft.crop_at", Map.of("block",Map.of("name","minecraft:wheat"))).value());
        assertEquals("0/1", chores(code, "numen.tasks", FREE, "minecraft.world", HERE, "minecraft.self", WELL,
                "minecraft.entities", List.of(), "minecraft.block", soil, "minecraft.block", air,
                "minecraft.items", List.of(normal), "minecraft.plain_kind","different").value());
        assertEquals("0/1", chores(code, "numen.tasks", FREE, "minecraft.world", HERE, "minecraft.self", WELL,
                "minecraft.entities", List.of(), "minecraft.block", soil, "minecraft.block",
                Map.of("name","minecraft:stone","in_reach",true)).value());
    }

    @Test
    void batchLimitsRejectInvalidValuesBeforeTouchingTheWorld() {
        for (String expression : List.of(CHORE + "{})", CHORE + "{stock=true,animals={}})",
                CHORE + "{stock='true'})",CHORE + "{cells={}})",CHORE + "{animals={1,2,3,4,5,6,7,8,9}})",
                CHORE + "{cells={{name='minecraft:stone',pos={}}}})", "minecraft.run_project('wall', 1, 'false')", "minecraft.run_project('wall', 0)", "minecraft.run_project('wall', 129)",
                "minecraft.recover_drops(33)", "minecraft.recover_drops(-1)", "minecraft.tend_farm({})", "minecraft.feed_animals({})")) {
            ScriptRun.Done done = assertInstanceOf(ScriptRun.Done.class, new LuaEngine().start("t",
                    expression, ApiRegistry.catalog(Modules.factory()), new ArrayList<String>()::add).start());
            assertFalse(done.ok(), expression);
            assertEquals("bad_argument", done.failure().get("kind"), expression);
        }
    }

    @Test void orderStopsAtChangedOrDoneAndChecksAgainBeforeDelivery() {
        String code = "return minecraft.run_order('gate', 8).action";
        var done = Map.of("action","done");
        for (var end : List.of("done","changed","need")) {
            assertEquals(end, chores(code, "minecraft.order_step", Map.of("action",end)).value());
        }
        var pos = Map.of("x",4,"y",2,"z",3);
        var deposit = Map.of("action","deposit","at",pos,"amount",8,"item","minecraft:iron_ingot");
        var nearby = Map.of("pos",pos);
        assertEquals("done", chores(code, "minecraft.order_step", deposit, "minecraft.entities", List.of(),
                "minecraft.self",nearby, "minecraft.order_step", deposit, "minecraft.order_station",8,
                "minecraft.order_step",done).value());
        assertEquals("changed", chores(code,"minecraft.order_step",deposit,"minecraft.entities",List.of(),
                "minecraft.self",nearby,"minecraft.order_step",Map.of("action","changed")).value());
        assertFalse(chores(code, "minecraft.order_step",deposit,"minecraft.entities",List.of("skeleton")).ok());
        assertFalse(chores("minecraft.run_order('gate',129)").ok());
    }

    @Test void layoutOnlyPlansAndBoundsAreas() {
        String corners = ",{x=8,y=64,z=6},{x=0,y=64,z=0})";
        assertEquals("63/28/4/56/56/7", chores("local r=minecraft.site_layout('road'" + corners
                + " local w=minecraft.site_layout('wall'" + corners + " local l=minecraft.site_layout('lights'" + corners
                + " local f=minecraft.site_layout('farm'" + corners
                + " return #r.cells .. '/' .. #w.cells .. '/' .. #l.cells .. '/' .. #f.cells .. '/' .. #f.soil .. '/' .. #f.water").value());
        assertFalse(chores("minecraft.site_layout('road',{x=0,y=1,z=0},{x=64,y=1,z=0})").ok());
        assertFalse(chores("minecraft.site_layout('wall',{x=0,y=0,z=0},{x=63,y=16,z=63})").ok());
        assertFalse(chores("minecraft.site_layout('farm',{x=1,y=2,z=1},{x=0,y=2,z=0},'stone')").ok());
    }

    @Test void toolsAndEquipmentUseOnlyNecessaryApprovedActions() {
        assertEquals("carried", chores("return minecraft.prepare_tool('stone_pickaxe',{x=1,y=2,z=3})",
                "minecraft.tool_ready",true).value());
        var helmet = Map.of("item","minecraft:iron_helmet","kind","plain","defense",2);
        assertEquals("plain", chores("return minecraft.upgrade_armor()[1].kind",
                "minecraft.armor_options",List.of(helmet)).value());
        assertEquals("1", chores("return tostring(#minecraft.upgrade_armor(true))",
                "minecraft.entities",List.of(),"minecraft.armor_options",List.of(helmet),
                "minecraft.wear",Map.of("slot","head"),"minecraft.entities",List.of(),"minecraft.armor_options",List.of()).value());
    }

    @Test void recoveryStopsBeforeTravelWhenFullOrOwnerMoves() {
        var site = Map.of("dimension","minecraft:overworld","pos",Map.of("x",1,"y",2,"z",3),"here",true);
        String code = "minecraft.recover_drops(4,{'iron_ingot'})";
        assertFalse(chores(code,"minecraft.owner_death_site",site,"minecraft.owner_death_site",site,
                "minecraft.entities",List.of(),"minecraft.pack_space",0).ok());
        assertFalse(chores(code,"minecraft.owner_death_site",site,"minecraft.owner_death_site",
                Map.of("here",false)).ok());
    }
}
