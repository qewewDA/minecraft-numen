package com.dwinovo.numen.plugins.minecraft.partner;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.dwinovo.numen.plugins.minecraft.partner.Attention.Activity.*;
import static org.junit.jupiter.api.Assertions.*;

class DaybookTest {
    static final String HERE="minecraft:overworld";
    static final BlockPos ZERO=new BlockPos(0,64,0);
    static Daybook.Cell stone(BlockPos pos) { return new Daybook.Cell(pos,"minecraft:stone"); }

    @Test void actionsMustAccumulateAndExpire() {
        var a=new Attention();
        a.add(MINE,1); a.add(MINE,2);
        assertEquals(IDLE,a.infer(2,false));
        a.add(MINE,3);
        assertEquals(MINE,a.infer(4,true));
        a.add(COMBAT,10);
        assertEquals(COMBAT,a.infer(90,true));
        assertEquals(MINE,a.infer(91,false));
        assertEquals(TRAVEL,a.infer(305,true));
        assertEquals(IDLE,a.infer(305,false));
    }
    @Test void newActivityTakesOverWithoutLosingDanger() {
        var a=new Attention();
        for (int i=0;i<28;i++) a.add(MINE,i);
        a.add(BUILD,31); a.add(BUILD,32);
        assertEquals(MINE,a.infer(32,false));
        a.add(BUILD,33);
        assertEquals(BUILD,a.infer(33,false));
        a.add(COMBAT,34); a.add(FARM,35); a.add(FARM,36); a.add(FARM,37);
        assertEquals(COMBAT,a.infer(114,true));
        assertEquals(FARM,a.infer(115,false));
        a.add(MINE,1);
        assertEquals(IDLE,a.infer(2,false));
    }
    @Test void failureBudgetIsFinite() {
        assertEquals(2400,Attention.cooldown(1));
        assertEquals(4800,Attention.cooldown(2));
        assertEquals(Long.MAX_VALUE,Attention.cooldown(3));
    }
    @Test void trailDoesNotBounceOnReturn() {
        var trail=List.of(ZERO,ZERO.east(8),ZERO.east(16));
        assertEquals(1,SoloPartner.previous(trail,-1,ZERO.east(16)));
        assertEquals(0,SoloPartner.previous(trail,1,ZERO.east(7)));
        assertEquals(-1,SoloPartner.previous(trail,0,ZERO.east()));
        assertEquals(-1,SoloPartner.previous(List.of(),-1,ZERO));
    }
    @Test void historyIsBoundedAndAuthorityIsNotPersisted() {
        Daybook b=new Daybook();
        b.mark("矿洞",HERE,ZERO); b.wish="minecraft:poppy"; b.volume=0; b.dream="建一间小屋";
        b.learn("墙",new Daybook.Lesson("build",HERE,List.of(stone(ZERO))));
        for (int i=0;i<140;i++) {
            b.record(i,"note","第"+i+"天",HERE,ZERO);
            b.practice("mine");
        }
        var tag=b.save(new CompoundTag());
        assertFalse(tag.contains("permission")); assertFalse(tag.contains("mode")); assertFalse(tag.contains("automatic"));
        Daybook again=Daybook.read(tag);
        assertTrue(again.readable()); assertFalse(again.isDirty());
        assertEquals(120,again.history.size()); assertEquals(21,again.history.get(0).id());
        assertEquals(99,again.practice.get("mine")); assertEquals(b.marks,again.marks);
        assertEquals(b.lessons,again.lessons); assertEquals(b.wish,again.wish);
        assertEquals(b.dream,again.dream); assertEquals(0,again.volume);
    }
    @Test void unknownFormatCannotBeSilentlyOverwritten() {
        var data=new Daybook().save(new CompoundTag()); data.putInt("version",999);
        var invalid=Daybook.read(data);
        assertFalse(invalid.readable());
        assertThrows(IllegalStateException.class,()->invalid.save(new CompoundTag()));
    }
    @Test void noScriptsAndNoMixedOrRepeatedCells() {
        assertFalse(Daybook.name("x'); error('oops"));
        assertFalse(Daybook.text("one\ntwo"));
        assertThrows(IllegalArgumentException.class,()->new Daybook.Lesson("sort",HERE,
                List.of(new Daybook.Cell(ZERO,"minecraft:stone';error()"))));
        assertThrows(IllegalArgumentException.class,()->new Daybook.Lesson("script",HERE,List.of(stone(ZERO))));
        assertThrows(IllegalArgumentException.class,()->new Daybook.Lesson("farm",HERE,List.of(stone(ZERO),stone(ZERO))));
        assertThrows(IllegalArgumentException.class,()->new Daybook.Lesson("sort",HERE,List.of(stone(ZERO),stone(ZERO.east()))));
    }
    @Test void markAndSkillLimitsPreservePreviousEntries() {
        var b=new Daybook();
        for (int i=0;i<48;i++) b.mark("mark"+i,HERE,ZERO);
        b.mark("mark1",HERE,ZERO.east());
        assertThrows(IllegalArgumentException.class,()->b.mark("another",HERE,ZERO));
        var l=new Daybook.Lesson("build",HERE,List.of(stone(ZERO)));
        for (int i=0;i<16;i++) b.learn("wall"+i,l);
        assertThrows(IllegalArgumentException.class,()->b.learn("wall17",l));
        assertEquals(ZERO.east(),b.marks.get("mark1").pos());
    }
}
