package com.dwinovo.numen.plugins.litematica;

import com.dwinovo.numen.api.sdk.BlockAt;
import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import net.minecraft.core.BlockPos;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 相交的子区域可能重复列出相同的格。只合并完全一致的状态，不替玩家裁决冲突。 */
final class ProjectionBill {
    private ProjectionBill() {}

    static LitematicaApi.Bill count(List<BlockAt> cells) {
        Map<BlockPos, String> seen = new HashMap<>();
        Map<String, Integer> all = new TreeMap<>();
        Map<BlockPos, Map<String, Integer>> sections = new TreeMap<>();
        int pairs = 0;
        for (BlockAt cell : cells) {
            BlockPos pos = cell.pos().immutable();
            String previous = seen.putIfAbsent(pos, cell.name());
            if (previous != null) {
                if (!previous.equals(cell.name())) {
                    throw new ApiError(ErrorKind.BAD_ARGUMENT,
                            "Conflicting projection states at " + pos.toShortString() + ". Select one sub-region first.", null);
                }
                continue;
            }
            int bracket = cell.name().indexOf('[');
            String block = bracket < 0 ? cell.name() : cell.name().substring(0, bracket);
            BlockPos corner = new BlockPos(pos.getX() & ~15, pos.getY() & ~15, pos.getZ() & ~15);
            Map<String, Integer> local = sections.computeIfAbsent(corner, ignored -> new TreeMap<>());
            if (local.merge(block, 1, Integer::sum) == 1 && ++pairs > 512) {
                throw new ApiError(ErrorKind.BAD_ARGUMENT, "Over 512 section material entries. Split the box.", null);
            }
            all.merge(block, 1, Integer::sum);
        }
        return new LitematicaApi.Bill(seen.size(), rows(all), sections.entrySet().stream()
                .map(e -> new LitematicaApi.Section(e.getKey(), rows(e.getValue()))).toList());
    }

    private static List<LitematicaApi.Material> rows(Map<String, Integer> counts) {
        return counts.entrySet().stream().map(e -> new LitematicaApi.Material(e.getKey(), e.getValue())).toList();
    }
}
