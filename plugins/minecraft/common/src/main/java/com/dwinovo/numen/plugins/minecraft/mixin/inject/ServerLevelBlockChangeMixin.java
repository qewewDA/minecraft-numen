package com.dwinovo.numen.plugins.minecraft.mixin.inject;

import com.dwinovo.numen.plugins.minecraft.scan.BlockSearch;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Feed every successful server-side block state change into the block search's shared index
 * ({@link BlockSearch#onBlockChange}).
 *
 * <p>{@code ServerLevel.onBlockStateChange} is the exact hook vanilla's own POI index consumes:
 * it fires for every change routed through {@code Level.setBlock} (players, pistons, explosions,
 * commands, growth, fluids) and for worldgen writes via {@code WorldGenRegion.setBlock}. The
 * handler is O(1) for irrelevant blocks and a single volatile read when no search or task has any
 * target registered, so this costs effectively nothing while no companion is looking for blocks.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelBlockChangeMixin {

    @Inject(method = "gameEvent(Lnet/minecraft/world/level/gameevent/GameEvent;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/level/gameevent/GameEvent$Context;)V", at = @At("HEAD"))
    private void numen$witness(net.minecraft.world.level.gameevent.GameEvent event, net.minecraft.world.phys.Vec3 at,
                               net.minecraft.world.level.gameevent.GameEvent.Context context, CallbackInfo ci) {
        com.dwinovo.numen.plugins.minecraft.partner.Witness.accept((ServerLevel)(Object)this,event,at,context);
    }

    @Inject(method = "onBlockStateChange", at = @At("HEAD"))
    private void numen$feedTargetIndex(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        BlockSearch.onBlockChange((ServerLevel) (Object) this, pos, oldState, newState);
    }
}
