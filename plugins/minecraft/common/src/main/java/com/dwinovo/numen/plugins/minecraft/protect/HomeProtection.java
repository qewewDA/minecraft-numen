package com.dwinovo.numen.plugins.minecraft.protect;

import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.api.Questions;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.permission.Action;
import com.dwinovo.numen.api.permission.Answer;
import com.dwinovo.numen.api.permission.Answerer;
import com.dwinovo.numen.api.permission.Facts;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.api.sdk.Example;
import com.dwinovo.numen.api.sdk.Fn;
import com.dwinovo.numen.api.sdk.Note;
import com.dwinovo.numen.api.sdk.Omitted;
import com.dwinovo.numen.api.sdk.Positional;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.permission.Verb;
import com.dwinovo.numen.plugins.minecraft.Constants;
import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.Optional;

/** 规划和每次实际动手都走权限层。每一份裁决只读对应维度的冻结快照。 */
public final class HomeProtection implements Answerer {

    static final String KEY = "numen_minecraft.protect.";
    static final int DEFAULT_RADIUS = 64;

    static final TagKey<Block> DO_NOT_BREAK = TagKey.create(Registries.BLOCK, new ResourceLocation("numen", "do_not_break"));
    private final ProtectedZone.Snapshot zones;

    HomeProtection(ProtectedZone.Snapshot zones) {
        this.zones = zones;
    }

    public static void install(NumenApi numen) {
        numen.answer(Questions.PERMIT, "protected_zones", new HomeProtection(ProtectedZone.Snapshot.EMPTY));
        numen.command(ProtectCommands.verb());
        numen.api(HomeProtection.class);
    }

    @Override
    public Answerer snapshot(NumenPlayer companion) {
        try {
            return new HomeProtection(ProtectedZone.snapshotForPlayer(companion));
        } catch (RuntimeException ex) {
            // 问题分发器会隔离抛异常的回答者。不能让存档异常把禁令也一并跳过。
            Constants.LOG.error("[numen-protect] Could not read protected areas, blocking terrain changes", ex);
            return new HomeProtection(null);
        }
    }

    @Override
    public Answer answer(Action action, Facts facts) {
        if (action.kind() != Verb.BREAK && action.kind() != Verb.PLACE) return Answer.ABSTAIN;
        BlockPos p = action.pos();
        if (zones == null || p == null) return unavailable();
        try {
            if (action.kind() == Verb.BREAK && action.state().is(DO_NOT_BREAK)) {
                return Answer.deny("this block is protected by #numen:do_not_break", Component.translatable(KEY + "tag"));
            }
            int x = p.getX(), y = p.getY(), z = p.getZ();
            if (action.kind() == Verb.PLACE) {
                if (zones.blocksPlacement(x, y, z)) return denied();
            } else {
                // 普通区保留主人点名开挖天然地形的能力，但不自动从区内开路或采矿。
                if (action.digPurpose() == Action.DigPurpose.TARGET) {
                    if (zones.blocksAutonomousBreak(x, y, z, action.state())) return denied();
                } else if (zones.firstHit(x, y, z) != null) {
                    return denied();
                } else if (action.digPurpose() == Action.DigPurpose.CLEAR_PATH
                        && ProtectedZone.isPlayerBuilt(action.state())
                        && (facts == null || !facts.belongsToOwner(p))) {
                    return Answer.deny("cannot break building materials to clear a path",
                            Component.translatable(KEY + "route"));
                }
            }
            return Answer.ABSTAIN;
        } catch (RuntimeException ex) {
            Constants.LOG.error("[numen-protect] Cannot check protected cell {}", p, ex);
            return unavailable();
        }
    }

    private static Answer unavailable() {
        return Answer.deny("protected area information is unavailable", Component.translatable(KEY + "unavailable"));
    }

    private static Answer denied() {
        return Answer.deny("the cell is in a protected area", Component.translatable(KEY + "denied"));
    }

    public record Radius(@Doc("Radius in blocks along each axis (1 to 256).") @Omitted("64")
                         @Positional Optional<Integer> radius) {}

    @Doc("The strict area saved at the owner's position in the owner's dimension.")
    public record SavedArea(String dimension, BlockPos center, int radius, boolean strict, boolean alreadyProtected) {}

    @Fn("Protect your owner's home from breaking and placing blocks, only at their explicit request.")
    @Example("minecraft.protect_home()")
    @Example("minecraft.protect_home(48)")
    @Note("Instant. The center is the owner's current position, even in another dimension. This saves a strict area "
            + "for all companions in this world. It never removes protection. Confirm only after success.")
    public static SavedArea protectHome(ServerCall call, Radius args) {
        int radius = args.radius().orElse(DEFAULT_RADIUS);
        if (radius < 1 || radius > ProtectedZone.MAX_RADIUS) {
            throw new ApiError(ErrorKind.BAD_ARGUMENT, "radius must be an integer from 1 to 256", null);
        }
        ServerPlayer owner = call.her().resolveOwnerPlayer();
        if (owner == null) throw new ApiError(ErrorKind.NOT_FOUND, "your owner is offline", null);
        BlockPos center = owner.blockPosition().immutable();
        ProtectedZone.Box requested = ProtectedZone.Box.around(owner.level().dimension(), center, radius, true,
                "家 (" + owner.getGameProfile().getName() + ")");
        final boolean existing;
        try {
            ProtectedZoneRegistry registry = ProtectedZoneRegistry.get(owner.getServer());
            existing = registry.all().contains(requested);
            if (registry.add(requested) == null) {
                throw new ApiError(ErrorKind.FAILED, "the protected area list is full", null);
            }
        } catch (IllegalStateException ex) {
            Constants.LOG.error("[numen-protect] Protected areas are unavailable and locked read-only", ex);
            throw new ApiError(ErrorKind.FAILED,
                    "The protected areas could not be read and are locked read-only to avoid overwriting them.", null);
        }
        try {
            owner.sendSystemMessage(ProtectCommands.saved(radius, requested));
        } catch (RuntimeException ex) {
            Constants.LOG.warn("[numen-protect] Saved area but could not notify owner", ex);
        }
        return new SavedArea(requested.dimension().location().toString(), center, radius, true, existing);
    }
}
