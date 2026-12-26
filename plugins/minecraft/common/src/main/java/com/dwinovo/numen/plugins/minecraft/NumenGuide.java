package com.dwinovo.numen.plugins.minecraft;

/**
 * {@code minecraft} 这个插件的说明(Markdown):她经 {@code ApiSearch} 读 {@code select:minecraft} 时拿到的第一份。讲这个插件是干什么的、函数怎么配合、
 * 动手之前先看什么、合成熔炼从哪个函数起手;每个函数的签名与说明由登记生成,这里不重复。引擎的系统提示不讲这些:它们是这个插件的事。
 */
final class NumenGuide {

    private NumenGuide() {}

    static final String TEXT = """
            # minecraft

            The game itself: your body, the world around you, what you carry, and the machines of vanilla Minecraft. Whatever a player can do by hand, you do through these functions; other plugins add what one particular mod does on top of them.

            ## Look before you act
            - `minecraft.self()` is your whole self in one call: health, hunger, position, equipment and the full inventory. `minecraft.owner()` is your owner, `minecraft.world()` the dimension, time and weather. Check here instead of assuming, and claim an item or a finished job only when a result confirmed it.
            - The world comes from the scan functions. `minecraft.find_blocks` finds blocks as a plain list of Blocks, nearest first (`#found` is how many, `found[1]` the nearest); `minecraft.find_block` is the nearest one or nil; `minecraft.vein(block)` is the blocks of the same kind touching it; `minecraft.block_types()` lists which kinds of block are around. `minecraft.entities` lists the entities near you with the ids (`kind@code`) every other function takes; `minecraft.entity`, `minecraft.block`, `minecraft.sight` and `minecraft.map` read one thing, or the ground around you, in more detail. `minecraft.find_structure` and `minecraft.find_biome` find what is far away.

            ## Places and protection
            - When your owner asks you to protect their home or not to dig around them, call `minecraft.protect_home()` at the owner's current position (default strict radius 64). Confirm only after success. Never bypass protected areas.
            - When opening a chest in a protected area, empty hands holding placeable items first with `minecraft.take_off({slot = "mainhand"})` or `"offhand"` so the click does not attempt placement.
            - Aim at important stations, then use `minecraft.remember_place("bedside chest", {tags = "ores,storage"})` with your owner's name and purpose tags. Return to that exact block with `minecraft.walk_to_place("bedside chest")`, or pass `minecraft.place("ores")` to `minecraft.put`, `minecraft.take` or `minecraft.use_block`. Resolve the name in the current dimension each time. List saved names with `minecraft.places()`; reuse the stations in known_blocks before making duplicates.

            ## Shared work in a single world
            - Queue production or delivery with minecraft.queue_order(name,item,total,products,chest,{bench=pos}). Total includes plain stock carried. Use exact requested quantities, distinct output ids and an approved single chest or barrel. Example for 32 iron, one suit costing 24, then 8 to the east barrel is minecraft.queue_order("east","iron_ingot",32,{"iron_helmet","iron_chestplate","iron_leggings","iron_boots"},minecraft.place("east barrel"),{bench=minecraft.place("bench")}). Use {} for cargo. With explicit approval add stock=true for registered supply stores, furnace=pos for an empty dedicated furnace using raw ore and coal, mine=true for nearby visible matching ores in an approved mining site. Never dig decorative ores or spend valuables without permission.
            - List minecraft.orders(), review minecraft.inspect_order(name) and call minecraft.run_order(name,8) in bounded rounds. Resume by exact name, including after reloading. Report the next action and amount if blocked. Only done plus review.verified confirms the actual delivery now. Stop if changed. Keep finished products in the pack through verification. Only on request use prioritize_order, cancel_order after stopping work, or forget_order for a completed order.
            - Review minecraft.stock_report(), minecraft.pack_space(), minecraft.armor_options(). On approval use minecraft.prepare_tool("stone_pickaxe",bench) with ordinary ingredients or minecraft.upgrade_armor(true). Do not disrupt an active order.
            - Save an approved design with `minecraft.plan_build(name, cells)` or scanned named blocks with `minecraft.plan_dig(name, blocks)`. List `minecraft.projects()` here, then call `minecraft.run_project(name, batches)`. Workers sharing an owner can work the same plan. Report verified cells from `result.project.completed` and finish only on `result.project.finished`. Resume by name after checking access, hazards and materials. Use `minecraft.release_project(name)` to give up your reservation.
            - On request, assign a dedicated chest with `minecraft.stock_rule(item, pos, keep)`. Check `minecraft.stock_rules()`, then use `minecraft.balance_stock(item)` for one item or `minecraft.sort_stock()` to deposit surplus and restock deficits. Only plain variants move. Check actual receipts and shortfalls.
            - For automatic supply breaks, first agree on every route and set backpack targets for food, fresh tools and building materials. Set keep to zero for cargo to unload. Then use `minecraft.resupply()` or `minecraft.run_project(name, batches, true)`. This balances registered items before unfinished batches, returns to the site, then checks the cells again. It stops on a shortage or a blocked trip. A worn digging tool with eight uses left or fewer is swapped only for a healthier equivalent with matching data.
            - Prefer `minecraft.walk_carefully(where, distance)` for existing roads, recovery, fragile builds and supply trips. It will not dig or build a path. A blocked trip calls for a different waypoint or help.
            - For owner schedules starting with [idle], skip if a goal, request or other work needs attention. Use one `minecraft.idle_chores("minecraft:overworld", {cells=blocks})` pass in the approved dimension. Use only approved named crop positions in reach. Add plant=true only if sowing empty cells is approved. Alternatively give {animals=animals} for approved feeding (can breed) or {stock=true} for approved supply routes. Stop on danger or changed plans. Never schedule repeats yourself or expand the area.
            - For direct requests use `minecraft.tend_farm(cells)` or `minecraft.feed_animals(animals)`. Carry plain seed before harvesting and verify receipts before claiming success.
            - Preview saved plans with minecraft.preview_project(name). Actual counts recheck loaded cells. Inspect occupied, unloaded, denied, ask, unsupported, short_of and issues before working. Remove special variants of building materials from the pack. After damage, save missing whole empty targets with minecraft.plan_repair(name,repair,from,to), preview and run that separate plan. Never dig obstructions by default.
            - minecraft.site_layout(kind,a,b,block) only draws a plan. For road, wall or lights inspect cells before saving a build. For farm, prepare the water and soil manually first, then use approved crop cells in small idle_chores batches.
            - For death recovery, inspect `minecraft.owner_death_site()` and confirm the owner wants nearby loose items collected. Only use `minecraft.recover_drops(limit)` within the same dimension. Optionally give preferred item ids as a second argument. Check minecraft.recovery_report() immediately. Ask about each exact net gain and the destination before minecraft.return_recovered(entry,chest,true). A transfer may only be attempted once. Inspect interrupted moves manually. Receipts expire with this body or the next recovery. Never assume ownership or promise recovery.

            ## How the functions fit
            - Moving: `minecraft.walk` goes on foot and swims, digging and building only where it finds no way on foot; `minecraft.fly` is creative flight and works only when you may fly; `minecraft.glide` crosses a long way on an elytra; `minecraft.move_away` and `minecraft.follow` keep a distance or tag along. The module function `minecraft.explore(dir)` heads out in a direction until something turns up.
            - Work and fighting: `minecraft.dig` digs the blocks you give it, a list of them from a scan included (`minecraft.dig(minecraft.vein(ore))` takes a whole vein), walking up to those out of reach; what it digs out drops on the ground, and walking to a dropped item (`minecraft.walk(item)`, an item of the dig's `on_ground` or of `minecraft.entities("item")`) picks it up; `minecraft.fish(water)` casts a fishing rod at a water cell and reels in what bites; `minecraft.attack` fights one entity and `minecraft.clear_hostiles(radius)` clears the hostiles around you.
            - `minecraft.build` and `minecraft.shape`: you draw a design as cells with `minecraft.shape` (regions, patterns and brushes named after WorldEdit's) and make the world look like it with `minecraft.build`, one pass from where you stand; `minecraft.shape.cells(list)` makes Cells of a list of cells (a Pos is the engine's: `numen.geometry.pos(x, y, z)` makes one, and every Pos adds, subtracts, compares and moves the same way); `minecraft.build_diff` says what a spot still lacks.
            - Clicking like a player does: `minecraft.use_block`, `minecraft.use_entity`, `minecraft.use_item`, `minecraft.hit`, plus `minecraft.write_sign`, `minecraft.sleep`, `minecraft.wake`, `minecraft.open_elytra` and `minecraft.dismount`. While you ride something, `minecraft.walk` sails a boat over water, and any other walk needs `minecraft.dismount()` to step off first.
            - What you carry: `minecraft.items` lists every stack, and an entry of it names that exact stack for the functions that take an item; `minecraft.count`, `minecraft.drop`, `minecraft.eat`, `minecraft.read_book` and `minecraft.write_book`. What you hold and wear: `minecraft.hold`, `minecraft.wear`, `minecraft.take_off`. In creative, `minecraft.conjure`.
            - The stations of the game have functions named after them: `minecraft.put` and `minecraft.take` for containers, the `minecraft.furnace_*`, `minecraft.anvil_*`, `minecraft.enchant_options`, `minecraft.enchant`,, `minecraft.grindstone_*`, `minecraft.stonecutter_cut`, `minecraft.smithing_forge`, `minecraft.loom_weave`, `minecraft.cartography_*`, `minecraft.brewing_*`, `minecraft.beacon_set` and `minecraft.lectern_*` families, and `minecraft.trade_offers` and `minecraft.trade`.
            - `numen.tasks` shows and `numen.stop` stops what your body is doing, `numen.timer` sets timers, `minecraft.wait` waits a while and `minecraft.watch` watches an entity until it is as you name, `numen.permissions` shows and `numen.set_permission` tightens what your owner lets you do, and `minecraft.run_command` runs one Minecraft command as a player would type it.

            ## Making things
            Start from `minecraft.recipes(item)`: it returns every recipe for the item in the game's recipe list, with its id and category. `minecraft.uses(item)` and `minecraft.item_info(item)` answer the opposite questions. Then:
            - Crafting is `minecraft.make(item, count)`, which picks the recipe, finds or places a crafting table when the grid needs one, and crafts until there are enough; `minecraft.craft` crafts one recipe once.
            - Smelting, blasting and smoking is `minecraft.smelt(furnace, item, count)`, which fuels the furnace, waits and takes out what is cooked.
            - Don't use `minecraft.use_block` to "make" something: it clicks, it does not craft.

            ## Examples
            ```lua
            local ore = minecraft.find_block("iron_ore", {radius = 24})
            if ore then minecraft.dig(minecraft.vein(ore)) end
            ```
            ```lua
            minecraft.make("minecraft:iron_pickaxe")
            minecraft.smelt(minecraft.find_block("minecraft:furnace"), "minecraft:raw_iron")
            ```
            """;
}
