package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.sdk.BlockAt;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.api.sdk.Example;
import com.dwinovo.numen.api.sdk.Fn;
import com.dwinovo.numen.api.sdk.Note;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.api.sdk.Pending;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Deed;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Move;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Moved;
import com.dwinovo.numen.plugins.minecraft.tools.station.Stations;
import com.dwinovo.numen.plugins.minecraft.build.BuildStates;
import com.dwinovo.numen.plugins.minecraft.build.Design;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Key;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Kind;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Project;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Route;
import com.dwinovo.numen.plugins.minecraft.place.PlaceBook;
import com.dwinovo.numen.plugins.minecraft.act.BlockDigger;
import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.item.Items;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Pig;
import com.dwinovo.numen.api.sdk.EntityRef;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.failure;
import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.invalid;

/** 工程和库存只提供计划、分工与复核。实际行动仍由现有脚本原语派发、征询、执行和报告。 */
public final class HomesteadApi {
    private HomesteadApi() {}

    public static void install(NumenApi api) {
        api.api(HomesteadApi.class);
    }

    public record Plan(@Doc("A unique owner-approved project name in this dimension.") String name,
                       @Doc("1 to 4096 distinct Blocks. Supply an explicit block id at every cell.") Design cells) {}
    public record Named(@Doc("Exact project name in this dimension.") String name) {}
    public record ProjectStatus(String name, String kind, int total,
                                @Doc("Number of cells in fully verified batches.") int completed,
                                int workers, boolean reservedByYou, boolean finished) {}
    public record ProjectBatch(ProjectStatus project,
                               @Doc("Up to 32 blocks still needed in the batch reserved by you.") List<BlockAt> cells) {}

    static String dimension(NumenPlayer her) {
        return her.level().dimension().location().toString();
    }

    private static Key key(ServerCall call, String name) {
        return new Key(dimension(call.her()), name);
    }

    static ProjectStatus status(Project p, UUID worker) {
        return new ProjectStatus(p.key.name(), p.kind == Kind.BUILD ? "build" : "dig",
                p.cells.size(), p.completed(), p.workers(), p.mine(worker) >= 0, p.complete());
    }

    @Fn("Save a construction plan in this world without placing anything. Share it with your owner's other companions.")
    @Example("minecraft.plan_build(\"wall\", {{name=\"stone\", pos={x=1,y=64,z=2}}})")
    @Note("Use minecraft.run_project to work on it in lower-first batches. Do not include liquid, air or overlapping cells.")
    public static ProjectStatus planBuild(ServerCall call, Plan plan) {
        return plan(call, plan, Kind.BUILD);
    }

    @Fn("Save an exact list of blocks to dig. Each block is checked now and again before work resumes.")
    @Example("minecraft.plan_dig(\"coal\", {{name=\"minecraft:coal_ore\", pos={x=1,y=64,z=2}}})")
    @Note("Use the result of minecraft.find_blocks. Never use a position without its block name.")
    public static ProjectStatus planDig(ServerCall call, Plan plan) {
        return plan(call, plan, Kind.DIG);
    }

    private static ProjectStatus plan(ServerCall call, Plan plan, Kind kind) {
        var her = call.her();
        List<Design.Cell> input = plan.cells().cells();
        if (input.isEmpty() || input.size() > ProjectBook.MAX_CELLS) throw invalid("Use 1 to 4096 blocks.");
        List<Design.Cell> cells = new ArrayList<>();
        var resolved = new HashMap<String, BuildStates.Resolved>();
        var occupied = new HashSet<BlockPos>();
        for (var cell : input) {
            String id = cell.block();
            BlockPos pos = cell.pos();
            if (id == null || id.length() > 256 || id.isBlank() || !id.equals(id.strip())
                    || !her.level().isInWorldBounds(pos) || !occupied.add(pos)) {
                throw invalid("Give distinct in-world cells, each with its block name.");
            }
            if (kind == Kind.DIG) {
                var expected = ResourceLocation.tryParse(id);
                ensureLoaded(her, pos);
                var state = her.level().getBlockState(pos);
                if (expected == null || !BuiltInRegistries.BLOCK.getKey(state.getBlock()).equals(expected)
                        || state.isAir() || !state.getFluidState().isEmpty()) {
                    throw invalid("A dig target changed or contains fluid. Scan again.");
                }
                cells.add(new Design.Cell(pos, expected.toString()));
            } else {
                BuildStates.Resolved block;
                try {
                    block = resolved.computeIfAbsent(id, BuildStates::resolve);
                } catch (IllegalArgumentException bad) {
                    throw invalid(bad.getMessage());
                }
                var desired = block.state();
                if ((desired.hasProperty(BlockStateProperties.BED_PART)
                        && desired.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD)
                        || (desired.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                        && desired.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)) {
                    throw invalid("Give the foot of each bed and only the lower half of each door or tall plant.");
                }
                var other = BuildStates.otherHalfOf(pos, desired);
                if (block.state().isAir() || !block.state().getFluidState().isEmpty()
                        || other != null && (!her.level().isInWorldBounds(other) || !occupied.add(other))) {
                    throw invalid("No air, fluid or overlapping multi-cell blocks in a saved design.");
                }
                cells.add(cell);
            }
        }
        if (kind == Kind.BUILD) cells.sort(Comparator.comparingInt(c -> c.pos().getY()));
        ProjectBook book = ProjectBook.forOwner(her);
        return status(book.create(key(call, plan.name()), kind, cells), call.companion());
    }

    @Fn("List saved projects in this dimension for you and your owner's other companions.")
    @Example("minecraft.projects()")
    public static List<ProjectStatus> projects(ServerCall call) {
        return ProjectBook.forOwner(call.her()).list(dimension(call.her())).stream()
                .map(p -> status(p, call.companion())).toList();
    }

    @Fn("Reserve one distinct batch for you. Normally use minecraft.run_project, which also does the work.")
    @Example("minecraft.project_batch(\"wall\")")
    @Note("A reservation survives a stopped script until released or this world closes. It never gives permission to change a block.")
    public static ProjectBatch projectBatch(ServerCall call, Named args) {
        Project p = ProjectBook.forOwner(call.her()).project(key(call, args.name()));
        UUID worker = call.companion();
        int index = p.reserve(worker);
        if (index < 0) {
            if (!p.complete()) throw failure("Other companions are working on all remaining batches.");
            return new ProjectBatch(status(p, worker), List.of());
        }
        try {
            List<BlockAt> pending = pending(call.her(), p.kind, p.batch(index));
            return new ProjectBatch(status(p, worker), pending);
        } catch (RuntimeException e) {
            p.release(worker);
            throw e;
        }
    }

    static void ensureLoaded(NumenPlayer her, BlockPos pos) {
        if (!her.level().isInWorldBounds(pos) || !her.level().isLoaded(pos)) {
            throw new ApiError(ErrorKind.NOT_FOUND, "Project cell is not loaded. Approach the site first.",
                    null, java.util.Map.of("pos", pos));
        }
    }

    static List<BlockAt> pending(NumenPlayer her, Kind kind, List<Design.Cell> batch) {
        var out = new ArrayList<BlockAt>();
        for (var cell : batch) {
            ensureLoaded(her, cell.pos());
            var state = her.level().getBlockState(cell.pos());
            if (kind == Kind.DIG) {
                if (state.isAir()) continue;
                if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(cell.block())
                        || !state.getFluidState().isEmpty()) {
                    throw failure("A dig target changed. Inspect the site before continuing.");
                }
            } else {
                var desired = ProjectSurvey.resolve(cell.block()).state();
                var other = BuildStates.otherHalfOf(cell.pos(), desired);
                if (other != null) ensureLoaded(her, other);
                var second = other == null ? null : her.level().getBlockState(other);
                if (ProjectSurvey.matches(desired, state, second)) continue;
                if (!state.isAir() || second != null && !second.isAir()) {
                    throw failure("A build cell or its second half is occupied. Inspect both before continuing.");
                }
            }
            out.add(new BlockAt(cell.block(), cell.pos()));
        }
        return List.copyOf(out);
    }

    @Fn("Verify your reserved batch against the world. Only a complete batch advances the checkpoint.")
    @Example("minecraft.check_project(\"wall\")")
    public static ProjectStatus checkProject(ServerCall call, Named args) {
        ProjectBook book = ProjectBook.forOwner(call.her());
        Project p = book.project(key(call, args.name()));
        if (!book.confirm(p, call.companion(), batch -> pending(call.her(), p.kind, batch).isEmpty())) {
            throw failure("The batch still has unfinished cells. Check materials, permissions and access.");
        }
        return status(p, call.companion());
    }

    @Fn("Release your unfinished batch to another companion without advancing the checkpoint.")
    @Example("minecraft.release_project(\"wall\")")
    public static boolean releaseProject(ServerCall call, Named args) {
        return ProjectBook.forOwner(call.her()).project(key(call, args.name())).release(call.companion());
    }

    @Fn("Forget one idle project's plan and progress on the owner's request. Does not undo any work.")
    @Example("minecraft.forget_project(\"wall\")")
    public static void forgetProject(ServerCall call, Named args) {
        ProjectBook.forOwner(call.her()).archive(key(call, args.name()));
    }

    public record Store(@Doc("An item id to route.") Item item,
                        @Doc("The exact chest, barrel or shulker box, usually minecraft.place(name).") BlockPos pos,
                        @Doc("Target number in the backpack, 0 to 256.") int keep) {}
    public record StoredItem(@Doc("The item id.") Item item) {}
    public record StockRoute(String item, BlockPos pos, String container, int keep,
                             @Doc("Kind mark for a plain stack. Never automatically deposit other variants.") String plainKind,
                             @Doc("True for food.") boolean food,
                             @Doc("For damageable items, carried pieces with more than eight uses left.") int usableTools,
                             @Doc("True for items that have durability.") boolean tool) {}

    static String id(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    @Fn("Map this item to one chest and set a backpack target shared by your owner's companions here. No items move.")
    @Example("minecraft.stock_rule(\"minecraft:bread\", {x=1,y=64,z=2}, 8)")
    @Note("Use only owner-approved dedicated stores. minecraft.balance_stock moves only plain stacks.")
    public static void stockRule(ServerCall call, Store args) {
        var her = call.her();
        ensureLoaded(her, args.pos());
        var state = her.level().getBlockState(args.pos());
        if (!state.is(Blocks.CHEST) && !state.is(Blocks.TRAPPED_CHEST) && !state.is(Blocks.BARREL)
                && !(state.getBlock() instanceof ShulkerBoxBlock)) throw invalid("Choose a chest, barrel or shulker box.");
        if (new ItemStack(args.item()).isEmpty()) throw invalid("Use an actual item id.");
        ProjectBook.forOwner(her).route(dimension(her), new Route(id(args.item()), args.pos().immutable(),
                PlaceBook.blockIdAt(her.level(), args.pos()), args.keep()));
    }

    @Fn("List the saved item routes in this dimension for automatic sorting and restocking.")
    @Example("minecraft.stock_rules()")
    public static List<StockRoute> stockRules(ServerCall call) {
        var her = call.her();
        List<StockRoute> routes = new ArrayList<>();
        for (var route : ProjectBook.forOwner(her).routes(dimension(her))) {
            var item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.tryParse(route.item()));
            if (item.isEmpty()) throw failure("A stock rule uses a missing item. Check the mod list.");
            String plain = plainKind(call, new StoredItem(item.get()));
            boolean tool = new ItemStack(item.get()).isDamageableItem();
            int usable = tool ? usableTools(her.getInventory().items, item.get()) : 0;
            routes.add(new StockRoute(route.item(), route.pos(), route.container(), route.keep(), plain,
                    item.get().isEdible(), usable, tool));
        }
        return routes;
    }

    static int usableTools(List<ItemStack> inventory, Item item) {
        int usable = 0;
        for (var stack : inventory) {
            if (stack.is(item) && !BlockDigger.worn(stack)) usable += stack.getCount();
        }
        return usable;
    }

    // 只有可用的非原样工具才抵扣补货数。磨损、附魔、改过名的工具从来不自动入库。
    static int plainTarget(int keep, int usable, int plain) {
        return Math.max(0, keep - Math.max(0, usable - plain));
    }

    @Fn("Forget an item's routing rule in this dimension. No items move.")
    @Example("minecraft.forget_stock(\"minecraft:bread\")")
    public static boolean forgetStock(ServerCall call, StoredItem args) {
        return ProjectBook.forOwner(call.her()).unroute(dimension(call.her()), id(args.item()));
    }

    public record Balance(@Doc("The item id.") String item,
                          @Doc("Plain items carried before the transfer.") int before,
                          @Doc("Backpack target.") int keep,
                          @Doc("Actual number deposited.") int put,
                          @Doc("Actual number withdrawn.") int took) {}

    @Fn("Move the surplus or deficit of one plain item to or from its registered container.")
    @Example("minecraft.balance_stock(\"minecraft:bread\")")
    @Note("Uses ordinary walking, container permissions and slot transfers. Verify the actual count when a container or backpack is full.")
    public static Pending<Balance> balanceStock(ServerCall call, StoredItem args) {
        return balance(call, args, false);
    }

    @Fn("Balance one registered supply. For tools, count usable carried variants toward the target but move only plain ones.")
    @Example("minecraft.supply_item(\"minecraft:iron_pickaxe\")")
    @Note("Use minecraft.resupply() for a full supply trip. The receipt reports the target for plain items only.")
    public static Pending<Balance> supplyItem(ServerCall call, StoredItem args) {
        return balance(call, args, true);
    }

    private static Pending<Balance> balance(ServerCall call, StoredItem args, boolean auto) {
        var her = call.her();
        String item = id(args.item());
        String here = dimension(her);
        var book = ProjectBook.forOwner(her);
        Route rule = book.routes(here).stream().filter(r -> r.item().equals(item)).findFirst()
                .orElseThrow(() -> new ApiError(ErrorKind.NOT_FOUND, "No stock rule for " + item + " here.", null));
        var plain = Stacks.Which.exactly(new ItemStack(args.item()));
        int before = Stacks.pick(her.getInventory(), plain).map(Stacks.Pick::count).orElse(0);
        boolean tool = auto && plain.exact().isDamageableItem();
        int usable = tool ? usableTools(her.getInventory().items, args.item()) : 0;
        int targetCount = tool ? plainTarget(rule.keep(), usable, before) : rule.keep();
        int surplus = before - targetCount;
        if (surplus == 0) return Pending.of(new Balance(item, before, targetCount, 0, 0));
        ensureLoaded(her, rule.pos());
        var target = her.level().getBlockEntity(rule.pos());
        if (target == null || !rule.container().equals(PlaceBook.blockIdAt(her.level(), rule.pos()))) {
            throw failure("The registered container changed. Confirm its location before updating the rule.");
        }
        // 走路和征询期间主人可能换箱、改规则或调背包。搬运前再对一遍，防止旧清单作用于新箱子。
        var check = new Deed((menu, worker) -> {
            ensureLoaded(her, rule.pos());
            if (worker != her || !here.equals(dimension(her)) || her.level().getBlockEntity(rule.pos()) != target
                    || !book.routes(here).contains(rule)
                    || (tool && usableTools(her.getInventory().items, args.item()) != usable)
                    || Stacks.pick(her.getInventory(), plain).map(Stacks.Pick::count).orElse(0) != before) {
                throw failure("Stock rule, container or backpack changed during the trip. Check again.");
            }
            return null;
        });
        var move = new Move(surplus > 0, plain, Math.abs(surplus), null, null, false, new Moved());
        return Stations.at(call, rule.pos(), null, "container", List.of(check, move),
                () -> new Balance(item, before, targetCount, surplus > 0 ? move.moved().count() : 0,
                        surplus < 0 ? move.moved().count() : 0));
    }

    @Fn("Get the stack kind of an ordinary unmodified item, to avoid consuming other variants.")
    @Example("minecraft.plain_kind(\"wheat_seeds\")")
    public static String plainKind(ServerCall call, StoredItem args) {
        return Stacks.code(new ItemStack(args.item()), call.her().level().registryAccess());
    }

    public record Field(@Doc("Owner-selected crop cell.") BlockPos pos) {}
    public record Crop(BlockAt block, String seed, boolean ready) {}

    @Fn("Read one loaded crop cell. Returns wheat, carrots, potatoes or beetroot, with seed and maturity, or nil.")
    @Example("minecraft.crop_at({x=1,y=64,z=2})")
    public static Optional<Crop> cropAt(ServerCall call, Field field) {
        var her = call.her();
        var pos = field.pos();
        ensureLoaded(her, pos);
        var state = her.level().getBlockState(pos);
        if (!(state.getBlock() instanceof CropBlock crop)) return Optional.empty();
        Item seed;
        if (state.is(Blocks.WHEAT)) seed = Items.WHEAT_SEEDS;
        else if (state.is(Blocks.CARROTS)) seed = Items.CARROT;
        else if (state.is(Blocks.POTATOES)) seed = Items.POTATO;
        else if (state.is(Blocks.BEETROOTS)) seed = Items.BEETROOT_SEEDS;
        else return Optional.empty();
        return Optional.of(new Crop(BlockAt.of(pos, state), id(seed), crop.isMaxAge(state)));
    }

    public record AnimalTarget(@Doc("Owner-selected adult cow, sheep, pig or chicken.") EntityRef animal) {}

    @Fn("Return the feed id for a selected adult animal ready to breed, or nil. No animal is fed.")
    @Example("minecraft.feed_for(\"cow@34ab12\")")
    public static Optional<String> feedFor(ServerCall call, AnimalTarget target) {
        var entity = call.entity(target.animal());
        if (!(entity instanceof Animal animal) || !animal.isAlive() || animal.getAge() != 0
                || animal.isInLove() || !animal.canFallInLove()) return Optional.empty();
        if (entity instanceof Cow || entity instanceof Sheep) return Optional.of(id(Items.WHEAT));
        if (entity instanceof Pig) return Optional.of(id(Items.CARROT));
        if (entity instanceof Chicken) return Optional.of(id(Items.WHEAT_SEEDS));
        return Optional.empty();
    }

    public record DeathSite(String dimension, BlockPos pos, boolean here) {}

    @Fn("Your online owner's last death as recorded by Minecraft, or nil. This does not prove any drops remain.")
    @Example("minecraft.owner_death_site()")
    public static Optional<DeathSite> ownerDeathSite(ServerCall call) {
        var owner = call.her().resolveOwnerPlayer();
        if (owner == null) throw failure("Your owner is not present.");
        return owner.getLastDeathLocation().map(p -> new DeathSite(p.dimension().location().toString(),
                p.pos(), p.dimension().equals(call.her().level().dimension())));
    }
}
