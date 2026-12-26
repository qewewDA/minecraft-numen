package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.api.sdk.Example;
import com.dwinovo.numen.api.sdk.Fn;
import com.dwinovo.numen.api.sdk.Omitted;
import com.dwinovo.numen.api.sdk.Pending;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.plugins.minecraft.act.BlockDigger;
import com.dwinovo.numen.plugins.minecraft.home.OrderBook.*;
import com.dwinovo.numen.plugins.minecraft.pathing.api.Snapshots;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.ToolChoice;
import com.dwinovo.numen.plugins.minecraft.place.PlaceBook;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Deed;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Move;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Moved;
import com.dwinovo.numen.plugins.minecraft.tools.CraftOps;
import com.dwinovo.numen.plugins.minecraft.tools.RecipeProbe;
import com.dwinovo.numen.plugins.minecraft.tools.station.Stations;
import com.dwinovo.numen.script.ApiError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.*;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.dwinovo.numen.plugins.minecraft.home.HomesteadApi.dimension;
import static com.dwinovo.numen.plugins.minecraft.home.HomesteadApi.ensureLoaded;
import static com.dwinovo.numen.plugins.minecraft.home.HomesteadApi.id;
import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.failure;
import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.invalid;

/** 交给工作台和容器任务执行，按实物重新盘点。工单只处理已知可按件计量的配方和普通物品。 */
public final class OrderApi {
    private OrderApi() {}

    public record Request(@Doc("Unique work order name.") String name, @Doc("Material id.") Item item,
                          @Doc("Total units including what is already carried. 1 to 256.") int count,
                          @Doc("Distinct single-output recipes made only of this material. Empty for cargo.") List<String> products,
                          @Doc("Dedicated single chest or barrel for the remainder.") BlockPos chest,
                          @Doc("Empty dedicated normal furnace.") @Omitted("no smelting") Optional<BlockPos> furnace,
                          @Doc("Existing crafting table.") @Omitted("no crafting") Optional<BlockPos> bench,
                          @Doc("Allow mining nearby reachable matching ores.") @Omitted("false") Optional<Boolean> mine,
                          @Doc("Allow drawing deficits from approved stock routes.") @Omitted("false") Optional<Boolean> stock) {}
    public record Named(@Doc("Exact order name.") String name) {}
    public record Summary(String name, String item, int count, int cost, int surplus, List<String> products,
                          int made, int put, BlockPos chest, boolean started, boolean finished, boolean next) {}
    public record Review(Summary order, int carried, int stored, int initial, List<Integer> productCounts,
                         int emptySlots, int missing, int fuelEstimate, boolean verified) {}
    public record Phase(Review review, String action, String item, int amount, BlockPos at) {}
    public record Supply(String item, BlockPos pos, int keep, int carried, int available, boolean checked) {}

    static Item item(String name) {
        var key = ResourceLocation.tryParse(name);
        if (key == null) throw invalid("Invalid item id.");
        return BuiltInRegistries.ITEM.getOptional(key).filter(i -> i != Items.AIR)
                .orElseThrow(() -> invalid("Unknown item: " + name));
    }

    static int count(NumenPlayer her, Item item) {
        return Stacks.pick(her.getInventory(), Stacks.Which.exactly(new ItemStack(item))).map(Stacks.Pick::count).orElse(0);
    }

    @Fn("Empty main backpack slots, excluding armor and offhand.")
    @Example("minecraft.pack_space()")
    public static int packSpace(ServerCall call) {
        return (int) call.her().getInventory().items.stream().filter(ItemStack::isEmpty).count();
    }

    static Container box(NumenPlayer her, BlockPos pos, String expected) {
        ensureLoaded(her, pos);
        var state = her.level().getBlockState(pos);
        var be = her.level().getBlockEntity(pos);
        if (!expected.equals(PlaceBook.blockIdAt(her.level(), pos))
                || !(state.is(Blocks.BARREL) || state.is(Blocks.CHEST)
                && state.getValue(BlockStateProperties.CHEST_TYPE) == ChestType.SINGLE)
                || !(be instanceof Container c) || be.saveWithoutMetadata().contains("LootTable")) {
            throw failure("Use a loaded dedicated single chest or barrel. Check for changes.");
        }
        return c;
    }

    static int contents(Container box, ItemStack sample) {
        int n = 0;
        for (int i = 0; i < box.getContainerSize(); i++) {
            ItemStack stack = box.getItem(i);
            if (Stacks.sameKind(stack, sample)) n += stack.getCount();
        }
        return n;
    }

    @Fn("Read plain backpack and dedicated stock counts. Unchecked stores show -1, never force chunk loading.")
    @Example("minecraft.stock_report()")
    public static List<Supply> stockReport(ServerCall call) {
        var her = call.her();
        var out = new ArrayList<Supply>();
        for (var rule : ProjectBook.forOwner(her).routes(dimension(her))) {
            var item = item(rule.item());
            int stored;
            try {
                stored = contents(box(her, rule.pos(), rule.container()), new ItemStack(item));
            } catch (ApiError unavailable) {
                stored = -1;
            }
            out.add(new Supply(rule.item(), rule.pos(), rule.keep(), count(her, item), stored, stored >= 0));
        }
        return out;
    }

    private static Id key(ServerCall call, String name) {
        return new Id(call.companion(), dimension(call.her()), name);
    }

    private static Summary summary(OrderBook book, Order o) {
        var p = o.plan;
        return new Summary(p.id().name(), p.item(), p.count(), p.cost(p.products().size()), p.surplus(),
                p.products().stream().map(Product::item).toList(), o.made(), o.put(), p.chest(), o.started(),
                o.finished(), book.first(o));
    }

    static List<Ingredient> recipe(NumenPlayer her, Item output) {
        var key = BuiltInRegistries.ITEM.getKey(output);
        var r = her.serverLevel().getRecipeManager().byKey(key).orElse(null);
        if (!(r instanceof ShapedRecipe || r instanceof ShapelessRecipe) || r.isSpecial()
                || !RecipeProbe.usableIngredients(r)) throw invalid("Need a standard crafting recipe with id " + key);
        var result = RecipeProbe.resultOf(r, her.level().registryAccess());
        if (result.getCount() != 1 || !Stacks.sameKind(result, new ItemStack(output))) throw invalid("Unexpected recipe output.");
        var inputs = r.getIngredients().stream().filter(i -> !i.isEmpty()).toList();
        if (inputs.isEmpty() || inputs.size() > 9) throw invalid("Unsupported ingredient count.");
        return inputs;
    }

    static int cost(NumenPlayer her, Item base, Item product) {
        List<Ingredient> inputs = recipe(her, product);
        for (var input : inputs) {
            if (!input.test(new ItemStack(base)) || java.util.Arrays.stream(input.getItems()).anyMatch(s -> !s.is(base))) {
                throw invalid("This recipe does not exclusively use " + id(base));
            }
        }
        return inputs.size();
    }

    static void plainIngredients(NumenPlayer her, List<Ingredient> inputs) {
        for (var stack : her.getInventory().items) {
            if (!stack.isEmpty() && !Stacks.sameKind(stack, new ItemStack(stack.getItem()))
                    && inputs.stream().anyMatch(i -> i.test(stack))) {
                throw failure("Put away named or special ingredients before automatic crafting.");
            }
        }
    }

    private static final Map<Item, Item> RAW = Map.of(Items.IRON_INGOT, Items.RAW_IRON, Items.COPPER_INGOT, Items.RAW_COPPER,
            Items.GOLD_INGOT, Items.RAW_GOLD);

    private static AbstractFurnaceBlockEntity furnace(NumenPlayer her, BlockPos pos, Item base) {
        ensureLoaded(her, pos);
        Item raw = RAW.get(base);
        if (raw == null || !her.level().getBlockState(pos).is(Blocks.FURNACE)
                || !(her.level().getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity f)) {
            throw failure("Use a dedicated normal furnace for iron, copper or gold.");
        }
        var recipe = her.serverLevel().getRecipeManager().getRecipeFor(RecipeType.SMELTING,
                new SimpleContainer(new ItemStack(raw)), her.level()).orElseThrow(() -> failure("Missing smelting recipe."));
        var output = RecipeProbe.resultOf(recipe, her.level().registryAccess());
        if (!Stacks.sameKind(output, new ItemStack(base)) || output.getCount() != 1 || recipe.getCookingTime() != 200) {
            throw failure("The smelting recipe changed. Review output and fuel manually.");
        }
        for (int i = 0; i < 3; i++) {
            var s = f.getItem(i);
            if (!s.isEmpty() && !Stacks.sameKind(s, new ItemStack(i == 0 ? raw : i == 1 ? Items.COAL : base))) {
                throw failure("Dedicated furnace contains other items.");
            }
        }
        return f;
    }

    @Fn("Queue a named production or cargo order. No blocks or items change. Review cost before running it.")
    @Example("minecraft.queue_order('gate','iron_ingot',32,{'iron_helmet','iron_chestplate','iron_leggings','iron_boots'},minecraft.place('east'),{bench=minecraft.place('workbench')})")
    public static Summary queueOrder(ServerCall call, Request args) {
        var her = call.her();
        if (args.products().size() > 16 || args.item() == Items.AIR) throw invalid("Invalid material or product count.");
        ensureLoaded(her, args.chest());
        String container = PlaceBook.blockIdAt(her.level(), args.chest());
        box(her, args.chest(), container);
        var products = new ArrayList<Product>();
        for (String s : args.products()) {
            var product = item(s);
            products.add(new Product(id(product), cost(her, args.item(), product)));
        }
        if (!products.isEmpty() && args.bench().isEmpty()) throw invalid("Choose a crafting table.");
        args.bench().ifPresent(pos -> bench(her, pos));
        args.furnace().ifPresent(pos -> {
            if (!furnace(her, pos, args.item()).isEmpty()) throw failure("Dedicated furnace must start empty.");
        });
        var book = OrderBook.forOwner(her);
        var plan = new Plan(key(call, args.name()), id(args.item()), args.count(), products, args.chest(), container,
                args.bench().orElse(null), args.furnace().orElse(null), args.mine().orElse(false), args.stock().orElse(false));
        return summary(book, book.enqueue(plan));
    }

    @Fn("Orders for this companion here, in priority order. Only the next unfinished order can run.")
    @Example("minecraft.orders()")
    public static List<Summary> orders(ServerCall call) {
        var book = OrderBook.forOwner(call.her());
        return book.list(call.companion(), dimension(call.her())).stream().map(o -> summary(book, o)).toList();
    }

    @Fn("Move an unstarted order to the front. Finish or cancel active work first.")
    @Example("minecraft.prioritize_order('gate')")
    public static void prioritizeOrder(ServerCall call, Named args) {
        OrderBook.forOwner(call.her()).prioritize(key(call, args.name()));
    }

    @Fn("Cancel an order at the owner's request after stopping any script. Existing items and furnace contents stay.")
    @Example("minecraft.cancel_order('gate')")
    public static void cancelOrder(ServerCall call, Named args) {
        var book = OrderBook.forOwner(call.her());
        Id id = key(call, args.name());
        if (book.get(id).finished()) throw invalid("Archive completed orders instead.");
        book.forget(id);
    }

    @Fn("Archive a completed order on request. This removes its duplicate protection.")
    @Example("minecraft.forget_order('gate')")
    public static void forgetOrder(ServerCall call, Named args) {
        var book = OrderBook.forOwner(call.her());
        Id id = key(call, args.name());
        if (!book.get(id).finished()) throw invalid("Stop and cancel unfinished orders instead.");
        book.forget(id);
    }

    private static Review review(ServerCall call, OrderBook book, Order o, boolean advance) {
        var her = call.her();
        var p = o.plan;
        Item base = item(p.item());
        int held = count(her, base);
        int stored = contents(box(her, p.chest(), p.container()), new ItemStack(base));
        var counts = p.products().stream().map(product -> count(her, item(product.item()))).toList();
        if (advance && !o.finished()) {
            if (!o.started() && p.furnace() != null && !furnace(her, p.furnace(), base).isEmpty()) {
                throw failure("Furnace changed before this order started.");
            }
            book.reconcile(o, held, stored, counts);
        }
        int missing = o.stocked() ? 0 : Math.max(0, p.count() - held);
        int raw = 0;
        int coal = 0;
        if (missing > 0 && p.furnace() != null) {
            var f = furnace(her, p.furnace(), base);
            raw = f.getItem(2).getCount();
            coal = f.getItem(1).getCount();
        }
        return new Review(summary(book, o), held, stored, o.initial(), counts, packSpace(call), missing,
                p.furnace() == null ? 0 : Math.max(0, (missing - raw + 7) / 8 - coal), o.finished() && o.matches(held, stored, counts));
    }

    @Fn("Read the current backpack and destination. Finished is historical, verified rechecks exact counts now.")
    @Example("minecraft.inspect_order('gate')")
    public static Review inspectOrder(ServerCall call, Named args) {
        var book = OrderBook.forOwner(call.her());
        return review(call, book, book.get(key(call, args.name())), false);
    }

    @Fn("Reconcile an order and suggest the next step from actual counts. Normally use minecraft.run_order.")
    @Example("minecraft.order_step('gate')")
    public static Phase orderStep(ServerCall call, Named args) {
        var her = call.her();
        var book = OrderBook.forOwner(her);
        var o = book.get(key(call, args.name()));
        var p = o.plan;
        var r = review(call, book, o, true);
        if (o.finished()) return new Phase(r, r.verified() ? "done" : "changed", p.item(), 0, p.chest());
        if (o.made() < p.products().size() && r.emptySlots() < 1) throw failure("Free a backpack slot for the next product.");
        if (o.stocked()) {
            if (o.made() < p.products().size()) {
                Product product = p.products().get(o.made());
                return new Phase(r, "craft", product.item(), 1, p.table());
            }
            return new Phase(r, "deposit", p.item(), p.surplus() - o.put(), p.chest());
        }
        Item base = item(p.item());
        if (p.furnace() != null) {
            var f = furnace(her, p.furnace(), base);
            int input = f.getItem(0).getCount(), output = f.getItem(2).getCount(), fuel = f.getItem(1).getCount();
            if (input + output > r.missing()) throw failure("Furnace has excess stock. Review it before resuming.");
            if (input == 0 && output > 0) return new Phase(r, "take", p.item(), output, p.furnace());
            if (input > 0) {
                if (her.level().getBlockState(p.furnace()).getValue(BlockStateProperties.LIT) || fuel > 0) {
                    return new Phase(r, "wait", p.item(), input, p.furnace());
                }
                int need = (input + 7) / 8;
                if (count(her, Items.COAL) < need) return fetch(call, p, r, Items.COAL, need - count(her, Items.COAL));
                return new Phase(r, "fuel", id(Items.COAL), need, p.furnace());
            }
        }
        var source = route(call, p, base);
        if (source != null) return new Phase(r, "supply", p.item(), Math.min(r.missing(), source.available()), source.pos());
        if (p.furnace() == null) return fetch(call, p, r, base, r.missing());
        var raw = RAW.get(base);
        int batch = Math.min(64, r.missing());
        if (count(her, raw) < batch) return fetch(call, p, r, raw, batch - count(her, raw));
        int coal = (batch + 7) / 8 - count(her, Items.COAL);
        if (coal > 0) return fetch(call, p, r, Items.COAL, coal);
        return new Phase(r, "smelt", id(raw), batch, p.furnace());
    }

    private static Supply route(ServerCall call, Plan p, Item material) {
        if (!p.stock()) return null;
        return stockReport(call).stream().filter(r -> r.item().equals(id(material)) && r.available() > 0
                && !r.pos().equals(p.chest())).findFirst().orElse(null);
    }

    private static Phase fetch(ServerCall call, Plan p, Review review, Item material, int amount) {
        var source = route(call, p, material);
        if (source != null) return new Phase(review, "supply", id(material), Math.min(amount, source.available()), source.pos());
        boolean ore = material == Items.COAL || RAW.containsValue(material);
        return new Phase(review, p.mine() && ore ? "mine" : "need", id(material), amount, p.chest());
    }

    static void bench(NumenPlayer her, BlockPos pos) {
        if (pos == null) throw failure("Choose a crafting table.");
        ensureLoaded(her, pos);
        if (!her.level().getBlockState(pos).is(Blocks.CRAFTING_TABLE)) throw failure("Crafting table changed.");
    }

    @Fn("Execute one checked station step for this order. Rechecks the station after travel and permission prompts.")
    @Example("minecraft.order_station('gate')")
    public static Pending<Integer> orderStation(ServerCall call, Named args) {
        var her = call.her();
        var book = OrderBook.forOwner(her);
        var o = book.get(key(call, args.name()));
        var phase = orderStep(call, args);
        var target = phase.at();
        ensureLoaded(her, target);
        var site = her.level().getBlockEntity(target);
        var check = new Deed((menu, worker) -> {
            ensureLoaded(worker, target);
            if (worker != her || book.get(key(call, args.name())) != o || worker.level().getBlockEntity(target) != site
                    || !phase.equals(orderStep(call, args))) throw failure("Station, order or inventory changed. Inspect again.");
            return null;
        });
        Item material = item(phase.item());
        if (phase.action().equals("craft")) {
            bench(her, target);
            Product product = o.plan.products().get(o.made());
            return Stations.at(call, target, CraftingMenu.class, "crafting table", List.of(check, new Deed((menu, worker) -> {
                bench(worker, target);
                if (book.get(key(call, args.name())) != o || !phase.equals(orderStep(call, args))
                        || cost(worker, item(o.plan.item()), material) != product.cost()) throw failure("Craft changed.");
                plainIngredients(worker, recipe(worker, material));
                var result = CraftOps.craft(new ResourceLocation(product.item()), 1, worker, menu);
                var after = review(call, book, o, true);
                if (result.crafted() != 1 || after.order().made() != phase.review().order().made() + 1) {
                    throw failure("Product or ingredient count not confirmed.");
                }
                return "crafted 1 " + product.item();
            })), () -> 1);
        }
        boolean put = switch (phase.action()) {
            case "deposit", "smelt", "fuel" -> true;
            case "supply", "take" -> false;
            default -> throw failure("No station action now: " + phase.action());
        };
        int slot = switch (phase.action()) { case "smelt" -> 0; case "fuel" -> 1; case "take" -> 2; default -> -1; };
        var move = new Move(put, Stacks.Which.exactly(new ItemStack(material)), phase.amount(),
                slot < 0 ? null : new int[]{slot}, null, false, new Moved());
        int before = count(her, material);
        return Stations.at(call, target, slot < 0 ? ChestMenu.class : AbstractFurnaceMenu.class,
                slot < 0 ? "container" : "furnace", List.of(check, move, new Deed((menu, worker) -> {
                    int moved = move.moved().count();
                    if (book.get(key(call, args.name())) != o || moved <= 0 || moved > phase.amount()
                            || count(worker, material) != before + (put ? -moved : moved)) throw failure("Transfer mismatch.");
                    var after = review(call, book, o, true);
                    if (phase.action().equals("deposit") && after.order().put() != phase.review().order().put() + moved) {
                        throw failure("Check the chest before resuming.");
                    }
                    return null;
                })), () -> move.moved().count());
    }

    public record Ore(@Doc("Ore to check.") BlockPos pos) {}
    @Fn("Check whether the actual selected tool can harvest this ore without using its last eight durability or Silk Touch.")
    @Example("minecraft.ore_ready({x=12,y=40,z=5})")
    public static boolean oreReady(ServerCall call, Ore args) {
        var her = call.her();
        ensureLoaded(her, args.pos());
        var state = her.level().getBlockState(args.pos());
        if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString()
                .matches("minecraft:(deepslate_)?(coal|iron|copper|gold)_ore")) return false;
        if (her.getBoundingBox().move(0, -1, 0).intersects(new net.minecraft.world.phys.AABB(args.pos()))) return false;
        for (var direction : net.minecraft.core.Direction.values()) {
            var adjacent = args.pos().relative(direction);
            if (!her.level().isInWorldBounds(adjacent) || !her.level().isLoaded(adjacent)) return false;
            var neighbor = her.level().getBlockState(adjacent);
            if (!neighbor.getFluidState().isEmpty() || direction == net.minecraft.core.Direction.UP
                    && neighbor.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
        }
        var data = Snapshots.of(her);
        var pick = new ToolChoice(data).best(state);
        if (data.creative() || pick.slot() < 0 || pick.slot() >= data.inventory().size()) return false;
        var stack = data.inventory().get(pick.slot());
        return !BlockDigger.worn(stack) && stack.isCorrectToolForDrops(state)
                && net.minecraft.world.item.enchantment.EnchantmentHelper.getItemEnchantmentLevel(
                net.minecraft.world.item.enchantment.Enchantments.SILK_TOUCH, stack) == 0;
    }

    @Fn("Is a usable stone or iron tool already carried? Rejects unsupported automatic replacements.")
    @Example("minecraft.tool_ready('stone_pickaxe')")
    public static boolean toolReady(ServerCall call, HomesteadApi.StoredItem args) {
        if (!id(args.item()).matches("minecraft:(stone|iron)_(pickaxe|axe|hoe|shovel|sword)")) {
            throw invalid("Stone or iron tools only.");
        }
        return HomesteadApi.usableTools(call.her().getInventory().items, args.item()) > 0;
    }

    public record Tool(@Doc("A stone or iron tool.") Item item, @Doc("Approved crafting table.") BlockPos at) {}
    @Fn("Make one missing plain stone or iron tool with plain ingredients. Never replaces a usable item of that type.")
    @Example("minecraft.replace_tool('stone_pickaxe', minecraft.place('workbench'))")
    public static Pending<Integer> replaceTool(ServerCall call, Tool args) {
        var her = call.her();
        var tool = args.item();
        if (!id(tool).matches("minecraft:(stone|iron)_(pickaxe|axe|hoe|shovel|sword)")) throw invalid("Stone or iron tools only.");
        if (HomesteadApi.usableTools(her.getInventory().items, tool) > 0) return Pending.of(0);
        bench(her, args.at());
        var key = BuiltInRegistries.ITEM.getKey(tool);
        var made = new AtomicInteger();
        return Stations.at(call, args.at(), CraftingMenu.class, "crafting table", List.of(new Deed((menu, worker) -> {
            bench(worker, args.at());
            if (HomesteadApi.usableTools(worker.getInventory().items, tool) > 0) return null;
            if (packSpace(call) == 0) throw failure("Free a backpack slot for the tool.");
            var allowed = key.getPath().startsWith("iron_") ? Set.of(Items.STICK, Items.IRON_INGOT)
                    : Set.of(Items.STICK, Items.COBBLESTONE, Items.BLACKSTONE, Items.COBBLED_DEEPSLATE);
            var ingredients = recipe(worker, tool);
            for (var input : ingredients) for (var candidate : input.getItems()) {
                if (!allowed.contains(candidate.getItem())) throw invalid("Review the changed tool recipe.");
            }
            plainIngredients(worker, ingredients);
            made.set(CraftOps.craft(key, 1, worker, menu).crafted());
            if (made.get() != 1 || count(worker, tool) != 1) throw failure("Tool not confirmed.");
            return "crafted 1 " + key;
        })), made::get);
    }

    public record Upgrade(String item, String kind, int defense) {}
    @Fn("Plain carried leather, chain or iron armor upgrades. Never suggests replacing custom gear, elytra or enchanted armor.")
    @Example("minecraft.armor_options()")
    public static List<Upgrade> armorOptions(ServerCall call) {
        var her = call.her();
        var result = new ArrayList<Upgrade>();
        for (var slot : List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
            var old = her.getItemBySlot(slot);
            if (!old.isEmpty() && (!(old.getItem() instanceof ArmorItem) || !ordinary(old))) continue;
            int best = old.isEmpty() ? 0 : ((ArmorItem)old.getItem()).getDefense();
            ItemStack winner = ItemStack.EMPTY;
            for (var s : her.getInventory().items) {
                if (s.getItem() instanceof ArmorItem armor && armor.getEquipmentSlot() == slot && ordinary(s)
                        && !BlockDigger.worn(s) && armor.getDefense() > best
                        && id(armor).matches("minecraft:(leather|chainmail|iron)_.*")) {
                    best = armor.getDefense();
                    winner = s;
                }
            }
            if (!winner.isEmpty()) result.add(new Upgrade(id(winner.getItem()),
                    Stacks.code(winner, her.level().registryAccess()), best));
        }
        return result;
    }

    private static boolean ordinary(ItemStack stack) {
        var copy = stack.copy();
        copy.setDamageValue(0);
        return Stacks.sameKind(copy, new ItemStack(stack.getItem()));
    }
}
