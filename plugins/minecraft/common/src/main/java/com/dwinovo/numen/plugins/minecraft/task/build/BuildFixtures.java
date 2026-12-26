package com.dwinovo.numen.plugins.minecraft.task.build;

import com.dwinovo.numen.api.entity.NumenPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.material.Fluids;

import java.util.function.Consumer;

/**
 * 收工阶段的善后:给工地外围的水重排流体 tick。
 */
final class BuildFixtures {

    private final NumenPlayer player;
    private final BuildTaskRecord r;

    BuildFixtures(NumenPlayer player, BuildTaskRecord r) {
        this.player = player;
        this.r = r;
    }

    /**
     * 收工时给紧贴工地外围一圈的水重排一次流体 tick。
     *
     * <p>我们落位不带邻居更新——那是为了不让原版中途改写图纸,但代价是<b>周围的水
     * 不知道世界变了</b>:在湖里砌一道墙,两侧的水停在过期状态;把水下的一块石头
     * 清掉,那个洞不会自己被水填上。踢一脚只需要在外壳上做,内部全是刚放好的方块。
     *
     * <p>只在有格子是"连带清空"那档时做:低档位不清场,挖不出会漏水的空腔。
     */
    void nudgeSurroundingWater(BlockPos siteMin, BlockPos siteMax) {
        if (r.targets.stream().noneMatch(t -> t.mode() == ReplaceMode.REPLACE_EMPTY)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        forEachShellCell(siteMin, siteMax, pos -> {
            if (level.isLoaded(pos) && level.getFluidState(pos).is(Fluids.WATER)) {
                level.scheduleTick(pos.immutable(), Fluids.WATER, Fluids.WATER.getTickDelay(level));
            }
        });
    }

    /**
     * 遍历包围盒 {@code [siteMin, siteMax]} 外围一圈的六个面(互不重叠、无重复)。
     * 回调收到的是复用的 {@link BlockPos.MutableBlockPos},需要留存时请调用 {@code immutable()}。
     */
    static void forEachShellCell(BlockPos siteMin, BlockPos siteMax, Consumer<BlockPos> action) {
        int minX = siteMin.getX();
        int minY = siteMin.getY();
        int minZ = siteMin.getZ();
        int maxX = siteMax.getX();
        int maxY = siteMax.getY();
        int maxZ = siteMax.getZ();
        int x0 = minX - 1;
        int x1 = maxX + 1;
        int y0 = minY - 1;
        int y1 = maxY + 1;
        int z0 = minZ - 1;
        int z1 = maxZ + 1;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // 底面与顶面:完整覆盖 [x0..x1] × [z0..z1]
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                action.accept(cursor.set(x, y0, z));
                action.accept(cursor.set(x, y1, z));
            }
        }
        // 北面与南面:Y 收窄至 [minY..maxY],避开底/顶面
        for (int x = x0; x <= x1; x++) {
            for (int y = minY; y <= maxY; y++) {
                action.accept(cursor.set(x, y, z0));
                action.accept(cursor.set(x, y, z1));
            }
        }
        // 西面与东面:Y 与 Z 均收窄至内盒范围,避开前四面
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                action.accept(cursor.set(x0, y, z));
                action.accept(cursor.set(x1, y, z));
            }
        }
    }
}
