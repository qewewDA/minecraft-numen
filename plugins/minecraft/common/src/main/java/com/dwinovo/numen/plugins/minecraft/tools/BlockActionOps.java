package com.dwinovo.numen.plugins.minecraft.tools;

import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import com.dwinovo.numen.api.area.Cells;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.sdk.Call;
import com.dwinovo.numen.api.sdk.EntityRef;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.api.sdk.Target;
import com.dwinovo.numen.plugins.minecraft.task.MouseButton;
import com.dwinovo.numen.plugins.minecraft.task.dig.DigCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.dig.DigTaskRecord;
import com.dwinovo.numen.plugins.minecraft.task.interact.InteractAtTaskRecord;
import com.dwinovo.numen.plugins.minecraft.task.interact.InteractEntityTaskRecord;
import com.dwinovo.numen.api.entity.NumenPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.util.Mth;

/**
 * 按键与挖的活:{@code minecraft.dig} 与 {@code minecraft.use_block/item/entity/hit} 各自认参数、造一件活,活的名字、调用 id 与期限的起点
 * 取自那次调用({@link ServerCall})。
 */
public final class BlockActionOps {

    /** dig 一次至多挖几格:帮助与快捷工具的 schema 写的范围就是它;读参数不查范围,受理时按它夹。 */
    public static final int MAX_DIG_COUNT = 256;

    /**
     * 单遍去重合并目标格:同格后写 {@code named} 覆盖前写 {@code named},且 {@code named} 始终覆盖 {@code plain}
     * (值 {@code null} 表示未附带方块)。
     */
    public static Map<BlockPos, BlockState> mergeTargets(List<Target> targets) {
        Map<BlockPos, BlockState> merged = new LinkedHashMap<>();
        for (Target target : targets) {
            BlockPos cell = target.cell();
            if (target.block() != null) {
                merged.put(cell, target.block().defaultBlockState());
            } else {
                merged.putIfAbsent(cell, null);
            }
        }
        return merged;
    }

    /** 同格只留一份,有无扫描结果的目标直接落在同一张小节位图里。 */
    public static Cells buildCells(List<Target> targets, long gameTime) {
        return targets.isEmpty() ? Cells.EMPTY : Cells.seen(mergeTargets(targets), gameTime);
    }

    /**
     * {@code dig}:挖点名的几格里要挖的,她站在原地手够得着的那些;{@code count} 可选,至多挖几格。点名的 Block 带着当时那里的方块,
     * 那一格换了别的就不挖;一格要挖的都没有(都是空气流体,或点名的方块都变了)当场拒收,工具结果直接说明——不先回"已受理"再在后台
     * 失败。手够不够得着在任务受理之前的准备里判({@link DigCompanionTask})。
     *
     * @param targets 点名的几格
     */
    public static DigTaskRecord dig(ServerCall src, List<Target> targets, Integer count) {
        NumenPlayer her = src.her();
        Level level = her.level();
        long gameTime = level.getGameTime();
        Cells cells = buildCells(targets, gameTime);
        String what = targets.size() == 1 ? com.dwinovo.numen.api.sdk.LuaCodecs.literal(targets.get(0))
                : "the " + targets.size() + " given";
        Set<Block> kinds = new LinkedHashSet<>();
        Set<Block> scannedKinds = new LinkedHashSet<>();
        boolean[] hasUnloaded = {false};
        DigCompanionTask.ChunkCache<LevelChunk> chunks = DigCompanionTask.ChunkCache.of(level);
        cells.forEach((x, y, z, seen) -> {
            if (seen != null) {
                scannedKinds.add(seen.state().getBlock());
            }
            BlockState now = chunks.stateIfLoaded(x, y, z);
            if (now == null) {
                // 未加载格不当作空气丢弃:留在任务集合中交由到达后的 onTick() + GateTerrain + mouse().dig 重核
                hasUnloaded[0] = true;
                if (seen != null) {
                    kinds.add(seen.state().getBlock());
                }
                return;
            }
            if (DigTaskRecord.wants(seen, now)) {
                kinds.add(now.getBlock());
            }
        });
        // 点名的格里已经没有要挖的了:不是写错,是那些东西不在了
        if (kinds.isEmpty() && !hasUnloaded[0]) {
            if (!scannedKinds.isEmpty()) {
                throw new ApiError(ErrorKind.NOT_FOUND, "the blocks given are all gone or have changed since they were "
                        + "seen, so I did not start", Call.of("minecraft.find_blocks", ids(scannedKinds).toArray()));
            }
            throw new ApiError(ErrorKind.NOT_FOUND, "the " + cells.size() + " cell(s) given hold nothing to dig — air "
                    + "or fluid — so I did not start", null);
        }
        int until = count == null ? DigTaskRecord.ALL : Mth.clamp(count, 1, MAX_DIG_COUNT);
        return new DigTaskRecord(src, gameTime, cells, kinds, until, labelFor(kinds), what);
    }

    /** 方块 id。 */
    private static List<String> ids(Set<Block> blocks) {
        return blocks.stream().map(b -> BuiltInRegistries.BLOCK.getKey(b).toString()).toList();
    }

    /** Short label for messages: the first target's path (e.g. "iron_ore"), "+N" if more. */
    private static String labelFor(Set<Block> targets) {
        if (targets.isEmpty()) {
            return "blocks";
        }
        Block first = targets.iterator().next();
        String path = BuiltInRegistries.BLOCK.getKey(first).getPath();
        return targets.size() == 1 ? path : path + "+" + (targets.size() - 1);
    }

    /**
     * {@code use block}({@code aim} 是那一格)与 {@code use item}({@code aim} 为 null,朝她此刻面对的方向)。
     *
     * @param holdTicks 按住几刻;0 是按一下
     * @param which     先拿到手上的那一种;用手上的为 null
     * @param sneak     按住潜行再点
     */
    public static InteractAtTaskRecord interactAt(ServerCall source, MouseButton button, BlockPos aim, int holdTicks,
                                                  Stacks.Which which, boolean sneak) {
        String bodyBound = InteractAtTaskRecord.bodyBoundReason(which == null ? null : which.item());
        if (bodyBound != null) {
            throw new ApiError(ErrorKind.BAD_ARGUMENT, bodyBound, null);
        }
        return new InteractAtTaskRecord(source, button, aim, holdTicks, which, sneak, false);
    }

    /** {@code use entity}:参数同 {@link #interactAt},按的是那一只实体;{@code at} 是点在它身上的哪一点(相对位置),不指定为 null。 */
    public static InteractEntityTaskRecord interactEntity(ServerCall source, MouseButton button, EntityRef entity,
                                                          int holdTicks, Stacks.Which which, boolean sneak,
                                                          net.minecraft.world.phys.Vec3 at) {
        return new InteractEntityTaskRecord(source, button, entity, holdTicks, which, sneak, at, false);
    }
}
