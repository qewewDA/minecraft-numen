package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.entity.BlockWriter;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.permission.Action;
import com.dwinovo.numen.api.permission.Permission;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.api.sdk.Example;
import com.dwinovo.numen.api.sdk.Fn;
import com.dwinovo.numen.api.sdk.Job;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.plugins.minecraft.WorkProfile;
import com.dwinovo.numen.plugins.minecraft.build.BuildStates;
import com.dwinovo.numen.plugins.minecraft.build.BuildValidity;
import com.dwinovo.numen.plugins.minecraft.build.Design;
import com.dwinovo.numen.plugins.minecraft.home.HomesteadApi.Named;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Key;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Kind;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Project;
import com.dwinovo.numen.plugins.minecraft.task.build.BuildCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.build.BuildTaskRecord.Target;
import com.dwinovo.numen.plugins.minecraft.tools.BuildOps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.failure;
import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.invalid;

/** 只看已加载现场，按当前权限报价。历史进度属于原工程，维修单独建档。 */
public final class ProjectSurvey {
    private ProjectSurvey() {}

    public record Issue(BlockPos pos, String reason) {}
    public record Preview(HomesteadApi.ProjectStatus project, int actual, int missing, int occupied, int unloaded,
                          int denied, int ask, int unsupported, Map<String,Integer> materials,
                          Map<String,Integer> shortOf, List<Issue> issues) {}
    public record Repair(@Doc("Existing build plan.") String name,
                         @Doc("New name for the repair plan.") String repair,
                         @Doc("First corner, inclusive.") BlockPos from,
                         @Doc("Opposite corner, inclusive.") BlockPos to) {}

    static BuildStates.Resolved resolve(String written) {
        try {
            return BuildStates.resolve(written);
        } catch (IllegalArgumentException bad) {
            throw invalid("Review the saved block or mod list. " + bad.getMessage());
        }
    }

    // 门和床必须两格都符合。全局忽略已有方块的选项不能让石头冒充一扇门。
    static boolean matches(BlockState desired, BlockState first, BlockState second) {
        if (!BuildValidity.sameBlockState(first, desired)) return false;
        if (desired.hasProperty(BlockStateProperties.BED_PART)) {
            return first.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT && second != null
                    && second.is(desired.getBlock()) && second.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD
                    && BuildValidity.sameBlockState(second, desired.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
        }
        if (desired.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            return first.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER && second != null
                    && second.is(desired.getBlock())
                    && second.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER
                    && BuildValidity.sameBlockState(second, desired.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        }
        return second == null;
    }

    private static Project project(ServerCall call, String name) {
        return ProjectBook.forOwner(call.her()).project(new Key(HomesteadApi.dimension(call.her()), name));
    }

    private static boolean loaded(NumenPlayer worker, BlockPos pos) {
        return worker.level().isInWorldBounds(pos) && worker.level().isLoaded(pos);
    }

    private static void issue(List<Issue> issues, BlockPos pos, String reason) {
        if (issues.size() < 16) issues.add(new Issue(pos, reason));
    }

    @Fn("Read all loaded cells of this plan, including completed batches. Permissions and shortages are estimates only.")
    @Example("minecraft.preview_project('gate')")
    public static Preview previewProject(ServerCall call, Named args) {
        var p = project(call, args.name());
        var her = call.her();
        var level = her.serverLevel();
        var gate = Permission.gateFor(her);
        boolean survival = !WorkProfile.of(her).freeMaterials();
        int actual = 0, missing = 0, occupied = 0, unloaded = 0, denied = 0, ask = 0, unsupported = 0;
        var issues = new ArrayList<Issue>();
        var resolved = new HashMap<String, BuildStates.Resolved>();
        var required = new LinkedHashMap<Item,Integer>();
        var materials = new LinkedHashMap<String,Integer>();
        var shortOf = new LinkedHashMap<String,Integer>();
        for (var cell : p.cells) {
            var pos = cell.pos();
            var block = p.kind == Kind.BUILD ? resolved.computeIfAbsent(cell.block(), ProjectSurvey::resolve) : null;
            var other = block == null ? null : BuildStates.otherHalfOf(pos, block.state());
            if (!loaded(her, pos) || other != null && !loaded(her, other)) {
                unloaded++;
                issue(issues, pos, "unloaded");
                continue;
            }
            var state = level.getBlockState(pos);
            var second = other == null ? null : level.getBlockState(other);
            if (block == null ? state.isAir() : matches(block.state(), state, second)) {
                actual++;
                continue;
            }
            if (block == null ? !BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(cell.block())
                    || !state.getFluidState().isEmpty() : !state.isAir() || second != null && !second.isAir()) {
                occupied++;
                issue(issues, pos, "occupied or changed");
                continue;
            }
            missing++;
            List<Action> actions;
            if (block == null) {
                actions = List.of(Action.breakBlock(pos, state));
            } else {
                var target = new Target(block.state(), block.item(), pos, block.label());
                if (target.noItem() || target.liquid() || target.desiredState().isAir()) {
                    unsupported++;
                    issue(issues, pos, "unsupported");
                    continue;
                }
                required.merge(block.item(), target.materialCount(), Integer::sum);
                actions = BlockWriter.placementActions(pos, block.state(), block.item(), level::getBlockState);
            }
            boolean refused = !level.getWorldBorder().isWithinBounds(pos)
                    || other != null && !level.getWorldBorder().isWithinBounds(other);
            boolean consent = false;
            for (var action : actions) {
                var verdict = gate.judgeLive(action, level);
                refused |= !verdict.allowed() && !verdict.asks();
                consent |= verdict.asks();
            }
            if (refused) {
                denied++;
                issue(issues, pos, "denied");
            } else if (consent) {
                ask++;
                issue(issues, pos, "ask");
            }
        }
        required.forEach((item,n) -> {
            String id = HomesteadApi.id(item);
            materials.put(id, n);
            int gap = n - OrderApi.count(her, item);
            if (survival && gap > 0) shortOf.put(id, gap);
            if (survival && her.getInventory().items.stream().anyMatch(s -> s.is(item)
                    && !Stacks.sameKind(s, new ItemStack(item)))) {
                issue(issues, p.cells.stream().filter(c -> resolved.get(c.block()).item() == item)
                        .findFirst().orElseThrow().pos(), "put away special variants of " + id);
            }
        });
        return new Preview(HomesteadApi.status(p, call.companion()), actual, missing, occupied, unloaded,
                denied, ask, unsupported, materials, shortOf, issues);
    }

    private static boolean inside(BlockPos pos, Repair r) {
        return pos.getX() >= Math.min(r.from().getX(),r.to().getX()) && pos.getX() <= Math.max(r.from().getX(),r.to().getX())
                && pos.getY() >= Math.min(r.from().getY(),r.to().getY()) && pos.getY() <= Math.max(r.from().getY(),r.to().getY())
                && pos.getZ() >= Math.min(r.from().getZ(),r.to().getZ()) && pos.getZ() <= Math.max(r.from().getZ(),r.to().getZ());
    }

    @Fn("Save a new repair plan containing only empty cells wholly inside a selected range. No blocks change.")
    @Example("minecraft.plan_repair('gate','gate patch',{x=1,y=65,z=2},{x=5,y=67,z=4})")
    public static HomesteadApi.ProjectStatus planRepair(ServerCall call, Repair r) {
        var p = project(call, r.name());
        if (p.kind != Kind.BUILD) throw invalid("Choose a building project.");
        var cells = new ArrayList<Design.Cell>();
        var resolved = new HashMap<String,BuildStates.Resolved>();
        for (var cell : p.cells) {
            if (!inside(cell.pos(), r)) continue;
            var block = resolved.computeIfAbsent(cell.block(), ProjectSurvey::resolve);
            var other = BuildStates.otherHalfOf(cell.pos(), block.state());
            if (other != null && !inside(other, r)) continue;
            HomesteadApi.ensureLoaded(call.her(), cell.pos());
            if (other != null) HomesteadApi.ensureLoaded(call.her(), other);
            var level = call.her().level();
            if (level.getBlockState(cell.pos()).isAir() && (other == null || level.getBlockState(other).isAir())) {
                cells.add(cell);
            }
        }
        if (cells.isEmpty()) throw failure("No complete empty targets in this range. Inspect occupied or partial cells.");
        return HomesteadApi.planBuild(call, new HomesteadApi.Plan(r.repair(), new Design(cells)));
    }

    @Fn("Build only the empty cells of your own reserved batch. Use minecraft.run_project for normal work.")
    @Example("minecraft.fill_build('gate')")
    public static Job<BuildCompanionTask.Placed> fillBuild(ServerCall call, Named args) {
        var p = project(call, args.name());
        int index = p.mine(call.companion());
        if (p.kind != Kind.BUILD || index < 0) throw failure("Reserve a building batch first.");
        var targets = HomesteadApi.pending(call.her(), p.kind, p.batch(index)).stream()
                .map(block -> new Design.Cell(block.pos(),block.name())).toList();
        return BuildOps.place(call, new Design(targets), true);
    }
}
