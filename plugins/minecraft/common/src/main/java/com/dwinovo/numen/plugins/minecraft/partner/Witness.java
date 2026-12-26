package com.dwinovo.numen.plugins.minecraft.partner;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.block.state.BlockState;
import com.dwinovo.numen.api.entity.NumenPlayer;

import java.util.*;

/** Server-thread only. Retains neither entities nor worlds. Only the player's own confirmed events count. */
public final class Witness {
    record Change(long time, String dimension, BlockPos pos, GameEvent event, BlockState state) {}
    private static final Map<ServerPlayer,Set<Witness>> ACTIVE = new WeakHashMap<>();
    final ArrayDeque<Change> changes = new ArrayDeque<>();
    boolean overflow;

    void subscribe(ServerPlayer owner) { ACTIVE.computeIfAbsent(owner,k->new HashSet<>()).add(this); }
    void close() {
        ACTIVE.values().removeIf(v->{v.remove(this); return v.isEmpty();});
        changes.clear(); overflow=false;
    }

    public static void accept(ServerLevel level, GameEvent event, net.minecraft.world.phys.Vec3 at, GameEvent.Context context) {
        if (event!=GameEvent.BLOCK_DESTROY && event!=GameEvent.BLOCK_PLACE && event!=GameEvent.CONTAINER_OPEN
                && event!=GameEvent.ENTITY_DAMAGE && event!=GameEvent.CONTAINER_CLOSE) return;
        if (!(context.sourceEntity() instanceof ServerPlayer owner) || owner instanceof NumenPlayer
                || !level.getServer().isSameThread() || owner.level()!=level) return;
        var feeds=ACTIVE.get(owner);
        if (feeds==null || level.getServer().isPublished() || owner.position().distanceToSqr(at)>64) return;
        var change=new Change(level.getGameTime(),level.dimension().location().toString(),
                BlockPos.containing(at),event,context.affectedState());
        for (var feed:feeds) {
            if (feed.changes.size()>=64) feed.overflow=true;
            else feed.changes.addLast(change);
        }
    }
}
