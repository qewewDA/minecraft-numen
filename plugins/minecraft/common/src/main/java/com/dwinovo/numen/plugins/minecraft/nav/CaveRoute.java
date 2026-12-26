package com.dwinovo.numen.plugins.minecraft.nav;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.sdk.BlockAt;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.plugins.minecraft.pathing.search.Searches;
import com.dwinovo.numen.plugins.minecraft.pathing.world.Semantics;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.FallingBlock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/** 已加载矿道内的保守返程检查。在游戏线程上执行，沿途只看现成的落脚点。 */
public final class CaveRoute {
    private CaveRoute() {}

    private static final int MAX_STEPS = 64;
    private static final int RADIUS = 48;
    private static final int LIGHT_GAP = 7;
    private static final int MAX_LIGHTS = 8;
    private static final Map<NumenPlayer, Trail> TRAILS = new WeakHashMap<>();

    public record CaveReport(@Doc("ready, arrived, unsafe_start, unsafe_exit, distant, different_level, blocked or budget.") String status,
                         @Doc("Ground cells starting at your feet, ending at the exit. At most 64 steps.") List<BlockPos> path,
                         @Doc("First step toward the exit, when there is one.") Optional<BlockPos> step,
                         @Doc("Proposed ground torches for the dark parts. Review the plan before placing any.") List<BlockAt> lights,
                         @Doc("A previously checked route suffix was checked again and reused.") boolean reused,
                         @Doc("Distinct ground columns and heights checked during this request.") int checked) {}

    record Trail(String dimension, List<BlockPos> path) {
        Trail {
            path = List.copyOf(path);
        }

        List<BlockPos> suffix(String current, BlockPos here, BlockPos exit, Predicate<BlockPos> valid) {
            if (!dimension.equals(current) || path.isEmpty() || !path.get(path.size() - 1).equals(exit)) return List.of();
            int index = path.indexOf(here);
            if (index < 0) return List.of();
            List<BlockPos> rest = path.subList(index, path.size());
            return rest.stream().allMatch(valid) ? List.copyOf(rest) : List.of();
        }
    }

    /** 只存坐标，不持有服务器、区块、同伴或权限快照。 */
    public static CaveReport inspect(NumenPlayer player, BlockPos exit) {
        ServerLevel level = player.serverLevel();
        BlockPos here = Feet.cell(player);
        String dimension = level.dimension().location().toString();
        Trail old = TRAILS.remove(player);
        if (player.isPassenger() || !player.onGround() || player.getAbilities().flying) {
            return empty("unsafe_start", 0);
        }
        Terrain terrain = Terrain.of(player);
        CaveReport report = plan(dimension, here, exit.immutable(), old,
                pos -> ground(level, terrain, pos), pos -> dark(level, pos), Searches.surveyLimit());
        if (!report.path().isEmpty()) TRAILS.put(player, new Trail(dimension, report.path()));
        return report;
    }

    private static boolean available(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos) && level.isLoaded(pos);
    }

    private static boolean ground(ServerLevel level, Terrain terrain, BlockPos pos) {
        if (!available(level, pos.below()) || !available(level, pos.above(2))) return false;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos side = pos.relative(d);
            if (!available(level, side)) return false;
            for (int y = -1; y <= 1; y++) {
                BlockPos cell = side.above(y);
                if (terrain.is(cell, Semantics.Kind.LAVA) || terrain.is(cell, Semantics.Kind.HAZARD)
                        || !terrain.state(cell).getFluidState().isEmpty()) return false;
            }
            // 相邻空列必须有一步能落到的地面。岩壁不算坑。
            if (terrain.state(side).isAir() && terrain.state(side.below()).isAir()
                    && (!available(level, side.below(2)) || !terrain.standingSpot(side.below(), Walking.careful()))) {
                return false;
            }
        }
        if (!(terrain.state(pos).isAir() || terrain.state(pos).is(net.minecraft.world.level.block.Blocks.TORCH))
                || !terrain.state(pos.above()).isAir() || terrain.state(pos.above(2)).getBlock() instanceof FallingBlock) return false;
        return terrain.state(pos.below()).isCollisionShapeFullBlock(level, pos.below())
                && terrain.standingSpot(pos, Walking.careful());
    }

    private static boolean dark(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isAir() && level.getBrightness(LightLayer.BLOCK, pos) <= 7
                && level.getBrightness(LightLayer.SKY, pos) <= 7
                && net.minecraft.world.level.block.Blocks.TORCH.defaultBlockState().canSurvive(level, pos);
    }

    private static CaveReport empty(String reason, int checked) {
        return new CaveReport(reason, List.of(), Optional.empty(), List.of(), false, checked);
    }

    /** 每次查询都有独立的现场检查表。达到预算时不返回未经检查的路线。 */
    static CaveReport plan(String world, BlockPos here, BlockPos exit, Trail old, Predicate<BlockPos> ground,
                       Predicate<BlockPos> dark, int limit) {
        if (Math.abs((long) here.getX() - exit.getX()) > RADIUS || Math.abs((long) here.getY() - exit.getY()) > RADIUS
                || Math.abs((long) here.getZ() - exit.getZ()) > RADIUS) return empty("distant", 0);
        if (here.getY() != exit.getY()) return empty("different_level", 0);
        Map<BlockPos, Boolean> checked = new HashMap<>();
        Predicate<BlockPos> valid = pos -> {
            Boolean known = checked.get(pos);
            if (known != null) return known;
            if (checked.size() >= limit) return false;
            boolean result = ground.test(pos);
            checked.put(pos, result);
            return result;
        };
        if (!valid.test(here)) return empty("unsafe_start", checked.size());
        if (!valid.test(exit)) return empty("unsafe_exit", checked.size());
        if (old != null) {
            var suffix = old.suffix(world, here, exit, valid);
            if (!suffix.isEmpty()) return found(suffix, dark, true, checked.size());
        }

        Map<BlockPos, BlockPos> previous = new HashMap<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        previous.put(here, here);
        queue.add(here);
        // 只走同层正交步。两格高的巷道不能把一格高差的跳跃当作可逆移动。
        int depth = 0;
        while (!queue.isEmpty() && depth <= MAX_STEPS) {
            int count = queue.size();
            for (int i = 0; i < count; i++) {
                BlockPos now = queue.remove();
                if (now.equals(exit)) {
                    var path = new ArrayList<BlockPos>();
                    for (BlockPos at = exit; !at.equals(here); at = previous.get(at)) path.add(at);
                    path.add(here);
                    Collections.reverse(path);
                    return found(List.copyOf(path), dark, false, checked.size());
                }
                if (depth == MAX_STEPS) continue;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    BlockPos next = now.relative(d);
                    if (previous.containsKey(next) || !valid.test(next)) continue;
                    previous.put(next, now);
                    queue.add(next);
                }
            }
            depth++;
        }
        return empty(checked.size() >= limit ? "budget" : "blocked", checked.size());
    }

    private static CaveReport found(List<BlockPos> path, Predicate<BlockPos> dark, boolean reused, int checked) {
        List<BlockAt> lights = new ArrayList<>();
        for (int i = 1; i < path.size() && lights.size() < MAX_LIGHTS; i++) {
            BlockPos pos = path.get(i);
            if (!dark.test(pos) || lights.stream().anyMatch(l -> l.pos().distManhattan(pos) < LIGHT_GAP)) continue;
            lights.add(new BlockAt("minecraft:torch", pos));
        }
        return new CaveReport(path.size() == 1 ? "arrived" : "ready", path,
                path.size() > 1 ? Optional.of(path.get(1)) : Optional.empty(), List.copyOf(lights), reused, checked);
    }
}
