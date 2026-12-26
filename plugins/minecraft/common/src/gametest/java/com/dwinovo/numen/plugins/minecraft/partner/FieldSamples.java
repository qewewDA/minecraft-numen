package com.dwinovo.numen.plugins.minecraft.partner;

import com.dwinovo.numen.api.entity.NumenPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.gameevent.GameEvent;

import java.util.List;

public final class FieldSamples {
    public static String lighting(BlockPos position) { return Lessons.light(position); }

    public static String copy(NumenPlayer her,BlockPos example,BlockPos target) {
        var level=her.serverLevel();
        var owner=new ServerPlayer(level.getServer(),level,
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(),"pal_owner"));
        owner.setPos(her.position());
        var lesson=new Lessons(owner,"wall");
        for (var pos:List.of(example,example.south())) {
            lesson.sample(owner,new Witness.Change(level.getGameTime(),Lessons.dimension(owner),pos,
                    GameEvent.BLOCK_PLACE,level.getBlockState(pos)));
        }
        var pattern=lesson.finish(owner);
        var translated=Lessons.translated(pattern,target);
        if (!translated.get(1).pos().equals(target.south())) throw new AssertionError("wrong anchor");
        try {
            Lessons.script(pattern,example,her,owner);
            throw new AssertionError("occupied site was accepted");
        } catch (IllegalArgumentException expected) { /* Only build in free cells. */ }
        return Lessons.script(pattern,target,her,owner);
    }

    public static String store(NumenPlayer her,BlockPos store) {
        var l=new Daybook.Lesson("sort",Lessons.dimension(her),List.of(new Daybook.Cell(store,"minecraft:bread")));
        return Lessons.script(l,null,her,her);
    }
}
