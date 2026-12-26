package com.dwinovo.numen.plugins.minecraft.gametest;

import com.dwinovo.numen.api.entity.CompanionFactory;
import com.dwinovo.numen.api.entity.NumenPlayer;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import static com.dwinovo.numen.plugins.minecraft.gametest.GameTestKit.*;

/**
 * 对一个目标做一件事的那几组函数:{@code minecraft.enchant}、{@code anvil}、{@code stonecutter}、{@code loom}、{@code trade}、
 * {@code beacon}、{@code lectern}、{@code brewing}、{@code smithing}、{@code grindstone}、{@code cartography},和在
 * 工作台上合的 {@code minecraft.craft}。每一条都照模型的样子从函数入口调一次:走过去、开、做、合全在那一次调用里,看世界里的结果、
 * 交回的值,和做完之后她面前没有开着的界面。
 */
public class StationGameTests {
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void pal_copies_taught_cells_and_protects_original(GameTestHelper helper) {
        BlockPos first=place(helper,new BlockPos(3,2,6),Blocks.COBBLESTONE);
        place(helper,new BlockPos(3,2,7),Blocks.COBBLESTONE);
        BlockPos empty=helper.absolutePos(new BlockPos(5,2,4));
        NumenPlayer her=spawnAt(helper,"pal_build",new BlockPos(3,2,4),false);
        her.getInventory().add(new ItemStack(Items.COBBLESTONE,2));
        ToolRun run=lua(her,com.dwinovo.numen.plugins.minecraft.partner.FieldSamples.copy(her,first,empty));
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd(),"copy failed "+run.receipt());
            for (var pos:java.util.List.of(first,first.south(),empty,empty.south()))
                helper.assertTrue(helper.getLevel().getBlockState(pos).is(Blocks.COBBLESTONE),"missing at "+pos);
            helper.assertTrue(her.getInventory().countItem(Items.COBBLESTONE)==0,"wrong material count");
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }

    @GameTest(template = "floor16", timeoutTicks = 240, batch = "numen_station")
    public static void pal_places_a_plain_torch(GameTestHelper helper) {
        place(helper,new BlockPos(4,1,4),Blocks.STONE);
        var spot=helper.absolutePos(new BlockPos(4,2,4));
        var her=spawnAt(helper,"pal_light",new BlockPos(3,2,4),false);
        her.getInventory().add(new ItemStack(Items.TORCH,2));
        ToolRun run=lua(her,com.dwinovo.numen.plugins.minecraft.partner.FieldSamples.lighting(spot));
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd(),"lighting failed "+run.receipt());
            helper.assertTrue(helper.getLevel().getBlockState(spot).is(Blocks.TORCH),"torch missing "+run.receipt());
            helper.assertTrue(her.getInventory().countItem(Items.TORCH)==1,"one torch should be used");
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }

    @GameTest(template = "floor16", timeoutTicks = 280, batch = "numen_station")
    public static void pal_sort_never_withdraws_when_named_items_inflate_the_count(GameTestHelper helper) {
        BlockPos store=place(helper,new BlockPos(5,2,4),Blocks.BARREL);
        var her=spawnAt(helper,"pal_deposit",new BlockPos(3,2,4),false);
        her.getInventory().add(new ItemStack(Items.BREAD,4));
        her.getInventory().add(new ItemStack(Items.BREAD,5).setHoverName(net.minecraft.network.chat.Component.literal("gift")));
        String op=com.dwinovo.numen.plugins.minecraft.partner.FieldSamples.store(her,store);
        ToolRun run=lua(her,("""
                minecraft.stock_rule("bread",%s,2)
                local function deposit() %s end
                local moved=deposit()
                minecraft.stock_rule("bread",%s,6)
                return moved.."/"..deposit()
                """).formatted(xyz(store),op,xyz(store)));
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd() && run.receipt().contains("2/0"),"deposit "+run.receipt());
            var barrel=(net.minecraft.world.Container)helper.getLevel().getBlockEntity(store);
            helper.assertTrue(barrel!=null && barrel.countItem(Items.BREAD)==2,"unexpected withdrawal");
            helper.assertTrue(her.getInventory().countItem(Items.BREAD)==7,"wrong personal inventory");
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }


    private static net.minecraft.server.level.ServerPlayer palOwner(NumenPlayer her) {
        var level=her.serverLevel();
        var owner=new net.minecraft.server.level.ServerPlayer(level.getServer(),level,
                new com.mojang.authlib.GameProfile(her.getOwnerUuid(),"pal_owner"));
        owner.setPos(her.position());
        her.setOnGround(true);
        return owner;
    }

    @GameTest(template = "floor16", timeoutTicks = 340, batch = "numen_station")
    public static void pal_iron_set_is_quoted_once_and_costs_24(GameTestHelper helper) {
        place(helper,new BlockPos(5,2,4),Blocks.CRAFTING_TABLE);
        var her=spawnAt(helper,"pal_smith",new BlockPos(3,2,4),false);
        var owner=palOwner(her);
        var pal=new com.dwinovo.numen.plugins.minecraft.partner.SoloPartner();
        her.getInventory().add(new ItemStack(Items.IRON_INGOT,32));
        var preview=pal.command(owner,her,"制作 铁甲",true);
        helper.assertTrue(preview.program()==null && her.getInventory().countItem(Items.IRON_INGOT)==32,"preview spent items");
        var go=pal.command(owner,her,"确认制作",true);
        helper.assertTrue(go.program()!=null,"no quote "+preview.text()+" "+go.text());
        helper.assertTrue(pal.command(owner,her,"confirm",true).program()==null,"approval reused");
        var run=lua(her,go.program());
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd(),"craft failed "+run.receipt());
            helper.assertTrue(her.getInventory().countItem(Items.IRON_INGOT)==8,"wrong cost "+run.receipt());
            for(var armor:java.util.List.of(Items.IRON_HELMET,Items.IRON_CHESTPLATE,Items.IRON_LEGGINGS,Items.IRON_BOOTS))
                helper.assertTrue(her.getInventory().countItem(armor)==1,"missing "+armor);
            helper.assertTrue(her.containerMenu==her.inventoryMenu,"menu left open");
            var returned=run.outcome.get().returned();
            helper.assertTrue(returned instanceof Number n && n.intValue()==4,"wrong count "+returned);
            helper.assertTrue(pal.finished(true,returned)!=null && pal.finished(true,returned)==null,"duplicate receipt");
            pal.close();
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }

    @GameTest(template = "floor16", timeoutTicks = 180, batch = "numen_station")
    public static void pal_live_inventory_and_changed_approvals(GameTestHelper helper) {
        var her=spawnAt(helper,"pal_quote",new BlockPos(3,2,4),false);
        var owner=palOwner(her);
        var pal=new com.dwinovo.numen.plugins.minecraft.partner.SoloPartner();
        owner.getInventory().add(new ItemStack(Items.IRON_INGOT,5));
        her.getInventory().add(new ItemStack(Items.IRON_INGOT,19));
        var arg=(net.minecraft.network.chat.contents.TranslatableContents)pal.answer(owner,her,"count minecraft:iron_ingot").getContents();
        helper.assertTrue(arg.getArgs()[1].equals(5) && arg.getArgs()[2].equals(19) && arg.getArgs()[3].equals(24),"wrong count");
        helper.assertTrue(pal.answer(owner,her,"armor")!=null && pal.answer(owner,her,"confirm")==null && !pal.observing(),"read armed action");
        pal.command(owner,her,"craft armor",true);
        helper.assertTrue(pal.command(owner,her,"confirm",true).program()==null,"borrowed owner materials");
        her.getInventory().add(new ItemStack(Items.OAK_PLANKS,4));
        pal.command(owner,her,"craft crafting_table",true);
        pal.command(owner,her,"cancel",true);
        helper.assertTrue(pal.command(owner,her,"confirm",true).program()==null,"cancel was ignored");
        pal.command(owner,her,"craft crafting_table",true);
        for(var stack:her.getInventory().items) if(stack.is(Items.OAK_PLANKS))
            stack.setHoverName(net.minecraft.network.chat.Component.literal("keep"));
        helper.assertTrue(pal.command(owner,her,"confirm",true).program()==null,"spent named ingredients");
        for(var stack:her.getInventory().items) if(stack.is(Items.OAK_PLANKS)) stack.resetHoverName();
        pal.command(owner,her,"craft crafting_table",true);
        var approved=pal.command(owner,her,"confirm",true);
        helper.assertTrue(approved.program()!=null,"personal grid rejected "+approved.text());
        var run=lua(her,approved.program());
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd(),"craft failed "+run.receipt());
            helper.assertTrue(her.getInventory().countItem(Items.CRAFTING_TABLE)==1
                    && her.getInventory().countItem(Items.OAK_PLANKS)==0,"workbench missing "+run.receipt());
            helper.assertTrue(owner.getInventory().countItem(Items.IRON_INGOT)==5,"owner inventory changed");
            pal.close();
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }

    @GameTest(template = "floor16", timeoutTicks = 160, batch = "numen_station")
    public static void pal_rechecks_materials_after_confirmation(GameTestHelper helper) {
        place(helper,new BlockPos(5,2,4),Blocks.CRAFTING_TABLE);
        var her=spawnAt(helper,"pal_recheck",new BlockPos(3,2,4),false);
        var owner=palOwner(her);
        var pal=new com.dwinovo.numen.plugins.minecraft.partner.SoloPartner();
        her.getInventory().add(new ItemStack(Items.OAK_PLANKS,8));
        pal.command(owner,her,"craft chest",true);
        var go=pal.command(owner,her,"confirm",true);
        helper.assertTrue(go.program()!=null,"unable to preview a chest "+go.text());
        for(int i=0;i<36;i++) if(her.getInventory().getItem(i).is(Items.OAK_PLANKS))
            her.getInventory().setItem(i,new ItemStack(Items.BIRCH_PLANKS,8));
        var run=lua(her,go.program());
        succeedWhen(helper,()->{
            helper.assertTrue(run.done() && run.ranToTheEnd(),"did not return partial receipt "+run.receipt());
            helper.assertTrue(run.outcome.get().returned() instanceof Number n && n.intValue()==0,"wrong receipt");
            helper.assertTrue(her.getInventory().countItem(Items.CHEST)==0 &&
                    her.getInventory().countItem(Items.BIRCH_PLANKS)==8,"used an unapproved substitute");
            pal.close();
            CompanionFactory.despawn(helper.getLevel().getServer(),her);
        });
    }

    /** 这一批的前置:和平难度 + 正午。 */
    @BeforeBatch(batch = "numen_station")
    public static void prepareStationBatch(ServerLevel level) {
        settleWorld(level, Difficulty.PEACEFUL, NOON);
    }

    /** 附魔台:先看三项(剑放进去再拿回来,什么都不花),再照第一项附魔——剑上了附魔回到她手里,青金石扣一块、经验扣一级。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void enchant_options_then_apply_brings_the_enchanted_item_back(GameTestHelper helper) {
        BlockPos table = place(helper, new BlockPos(5, 2, 4), Blocks.ENCHANTING_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_enchanter", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.DIAMOND_SWORD));
        companion.getInventory().add(new ItemStack(Items.LAPIS_LAZULI, 3));
        companion.giveExperienceLevels(30);
        ToolRun run = lua(companion, "local t = " + xyz(table) + "\nlocal o = minecraft.enchant_options(t, \"diamond_sword\")\n"
                + "local r = minecraft.enchant(t, \"diamond_sword\", 1)\n"
                + "return #o.options .. \"/\" .. tostring(o.options[1].offered) .. \"/\" .. o.levels .. \"/\" .. r.item "
                + ".. \"/\" .. tostring(r.enchantments ~= nil)");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("3/true/30/minecraft:diamond_sword/true"),
                    "options and apply did not hand back the three options and the enchanted sword: " + run.receipt());
            var sword = companion.getInventory().items.stream().filter(it -> it.is(Items.DIAMOND_SWORD)).findFirst();
            helper.assertTrue(sword.isPresent() && sword.get().isEnchanted(), "she carries no enchanted sword");
            helper.assertTrue(companion.getInventory().countItem(Items.LAPIS_LAZULI) == 2
                            && companion.experienceLevel == 29,
                    "she has " + companion.getInventory().countItem(Items.LAPIS_LAZULI) + " lapis and "
                            + companion.experienceLevel + " levels, not 2 and 29");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the enchanting table was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 等级不够:原版什么也不做,这次调用如实失败——这一项要几级、她有几级;剑没附魔,和青金石一起回到她的背包。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void enchant_apply_without_the_levels_says_what_it_asks_and_gives_all_back(GameTestHelper helper) {
        BlockPos table = place(helper, new BlockPos(5, 2, 4), Blocks.ENCHANTING_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_poor_enchanter", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.DIAMOND_SWORD));
        companion.getInventory().add(new ItemStack(Items.LAPIS_LAZULI, 3));
        ToolRun apply = lua(companion, "minecraft.enchant(" + xyz(table) + ", \"diamond_sword\", 1)");

        succeedWhen(helper, () -> {
            helper.assertTrue(apply.done(), "the call has not finished");
            helper.assertTrue(!apply.succeeded() && apply.outcome().contains("experience levels")
                            && apply.outcome().contains("you have 0 levels")
                            && apply.outcome().contains("gave back 1 diamond_sword, 1 lapis_lazuli"),
                    "the refusal does not say what it asks and what came back: " + apply.outcome());
            var sword = companion.getInventory().items.stream().filter(it -> it.is(Items.DIAMOND_SWORD)).findFirst();
            helper.assertTrue(sword.isPresent() && !sword.get().isEnchanted()
                            && companion.getInventory().countItem(Items.LAPIS_LAZULI) == 3,
                    "the sword and the three lapis are not back in her inventory as they were");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the enchanting table was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /**
     * 铁砧的两件事:给剑改名,用一块铁锭修镐。剑叫新名字、镐的损耗少了、铁锭用掉,各花一级经验(交回的值里说花了几级),界面合上。
     */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void anvil_rename_and_combine_take_the_result_and_spend_levels(GameTestHelper helper) {
        BlockPos anvil = place(helper, new BlockPos(5, 2, 4), Blocks.ANVIL);
        NumenPlayer companion = spawnAt(helper, "gametest_smith", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.IRON_SWORD));
        ItemStack worn = new ItemStack(Items.IRON_PICKAXE);
        worn.setDamageValue(100);
        companion.getInventory().add(worn);
        companion.getInventory().add(new ItemStack(Items.IRON_INGOT));
        companion.giveExperienceLevels(5);
        ToolRun run = lua(companion, "local a = " + xyz(anvil) + "\n"
                + "local n = minecraft.anvil_rename(a, \"iron_sword\", \"Excalibur\")\n"
                + "local c = minecraft.anvil_combine(a, \"iron_pickaxe\", \"iron_ingot\")\n"
                + "return n.item.item .. \"/\" .. n.levels .. \"/\" .. c.item.item .. \"/\" .. c.levels");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd()
                            && run.receipt().contains("minecraft:iron_sword/1/minecraft:iron_pickaxe/1"),
                    "rename and combine did not hand back the two items at one level each: " + run.receipt());
            var sword = companion.getInventory().items.stream().filter(it -> it.is(Items.IRON_SWORD)).findFirst();
            helper.assertTrue(sword.isPresent() && sword.get().getHoverName().getString().equals("Excalibur"),
                    "no sword named Excalibur in her inventory");
            var pick = companion.getInventory().items.stream().filter(it -> it.is(Items.IRON_PICKAXE)).findFirst();
            helper.assertTrue(pick.isPresent() && pick.get().getDamageValue() < 100
                            && companion.getInventory().countItem(Items.IRON_INGOT) == 0,
                    "the pickaxe was not repaired with the ingot");
            helper.assertTrue(companion.experienceLevel == 3, "her level is " + companion.experienceLevel + ", not 3");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the anvil was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 切石机:四块石头切成石砖,按产物点名配方。四块都切了(交回的是到手的件数,不是成品格里的那一件),界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void stonecutter_cut_cuts_every_item_into_the_named_result(GameTestHelper helper) {
        BlockPos cutter = place(helper, new BlockPos(5, 2, 4), Blocks.STONECUTTER);
        NumenPlayer companion = spawnAt(helper, "gametest_mason", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.STONE, 4));
        ToolRun cut = lua(companion, "return minecraft.stonecutter_cut(" + xyz(cutter) + ", \"stone\", \"stone_bricks\")");

        succeedWhen(helper, () -> {
            helper.assertTrue(cut.done(), "the program has not finished");
            helper.assertTrue(cut.ranToTheEnd() && Long.valueOf(4).equals(cut.value()),
                    "cut did not hand back 4: " + cut.receipt());
            helper.assertTrue(companion.getInventory().countItem(Items.STONE_BRICKS) == 4
                            && companion.getInventory().countItem(Items.STONE) == 0,
                    "she carries " + companion.getInventory().countItem(Items.STONE_BRICKS) + " stone bricks and "
                            + companion.getInventory().countItem(Items.STONE) + " stone");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the stonecutter was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 织布机:按图案的 id 往白旗上织一层红色的底条。旗帜带着这一层回到她手里,染料用掉,界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void loom_weave_puts_the_named_pattern_on_the_banner(GameTestHelper helper) {
        BlockPos loom = place(helper, new BlockPos(5, 2, 4), Blocks.LOOM);
        NumenPlayer companion = spawnAt(helper, "gametest_weaver", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.WHITE_BANNER));
        companion.getInventory().add(new ItemStack(Items.RED_DYE));
        ToolRun weave = lua(companion, "local layer = minecraft.loom_weave(" + xyz(loom)
                + ", \"white_banner\", \"red_dye\", \"stripe_bottom\").banner_layers[1]\n"
                + "return layer.pattern .. \" \" .. layer.color");

        succeedWhen(helper, () -> {
            helper.assertTrue(weave.done(), "the program has not finished");
            helper.assertTrue(weave.ranToTheEnd() && weave.receipt().contains("minecraft:stripe_bottom red"),
                    "weave did not hand back the banner with its pattern: " + weave.receipt());
            var banner = companion.getInventory().items.stream().filter(it -> it.is(Items.WHITE_BANNER)).findFirst();
            var layers = banner.map(it -> it.getTagElement("BlockEntityTag"))
                    .map(entity -> entity.getList("Patterns", net.minecraft.nbt.Tag.TAG_COMPOUND))
                    .orElse(new net.minecraft.nbt.ListTag());
            helper.assertTrue(layers.size() == 1 && layers.getCompound(0).getString("Pattern")
                            .equals(net.minecraft.core.registries.BuiltInRegistries.BANNER_PATTERN
                                    .get(net.minecraft.world.level.block.entity.BannerPatterns.STRIPE_BOTTOM).getHashname()),
                    "she carries no banner with the bottom stripe woven on it");
            helper.assertTrue(companion.getInventory().countItem(Items.RED_DYE) == 0, "the dye was not used");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the loom was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /**
     * 和村民交易:看它的交易表,把第一笔(两颗绿宝石换六个面包)做两次。她带的绿宝石够做三次,做的正好是两次:面包十二个,绿宝石剩三颗,
     * 这一笔的已用次数是二,付款格里剩的回到背包,界面合上。
     */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void trade_buy_makes_the_trade_exactly_as_many_times_as_asked(GameTestHelper helper) {
        var villager = net.minecraft.world.entity.EntityType.VILLAGER.create(helper.getLevel());
        BlockPos at = helper.absolutePos(new BlockPos(8, 2, 8));
        villager.moveTo(at.getX() + 0.5, at.getY(), at.getZ() + 0.5, 0.0f, 0.0f);
        villager.setNoAi(true);
        villager.setVillagerData(villager.getVillagerData()
                .setProfession(net.minecraft.world.entity.npc.VillagerProfession.FARMER));
        var offers = villager.getOffers();
        offers.clear();
        offers.add(new net.minecraft.world.item.trading.MerchantOffer(
                new ItemStack(Items.EMERALD, 2), new ItemStack(Items.BREAD, 6), 5, 1, 0.0f));
        helper.getLevel().addFreshEntity(villager);
        NumenPlayer companion = spawnAt(helper, "gametest_buyer", new BlockPos(6, 2, 8), false);
        // 这条测的是交易本身;右键别人的村民要不要问主人另有用例,这里让主人选"全放行"
        com.dwinovo.numen.api.permission.PermissionStore.of(companion.getServer(), companion.getOwnerUuid())
                .preset(companion.getUUID(), com.dwinovo.numen.permission.Preset.BYPASS);
        companion.getInventory().add(new ItemStack(Items.EMERALD, 7));
        ToolRun run = lua(companion, "local v = " + ref(villager) + "\nlocal o = minecraft.trade_offers(v)\n"
                + "local b = minecraft.trade(v, 1, 2)\n"
                + "return #o.offers .. \"/\" .. o.offers[1].gives.item .. \"/\" .. o.offers[1].asks[1].count .. \"/\" "
                + ".. o.offers[1].max .. \"/\" .. b.trades .. \"/\" .. b.got.count");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("1/minecraft:bread/2/5/2/12"),
                    "offers and buy did not hand back the trade and the two purchases: " + run.receipt());
            helper.assertTrue(companion.getInventory().countItem(Items.BREAD) == 12
                            && companion.getInventory().countItem(Items.EMERALD) == 3 && offers.get(0).getUses() == 2,
                    "she holds " + companion.getInventory().countItem(Items.BREAD) + " bread and "
                            + companion.getInventory().countItem(Items.EMERALD) + " emeralds after "
                            + offers.get(0).getUses() + " uses");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the trade was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 信标:一层金字塔,付一块铁锭定成急迫。信标的主效果是急迫,铁锭用掉一块,界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void beacon_set_pays_and_sets_the_named_effect(GameTestHelper helper) {
        BlockPos beacon = place(helper, new BlockPos(5, 2, 4), Blocks.BEACON);
        for (int x = 4; x <= 6; x++) {
            for (int z = 3; z <= 5; z++) {
                place(helper, new BlockPos(x, 1, z), Blocks.IRON_BLOCK);
            }
        }
        NumenPlayer companion = spawnAt(helper, "gametest_keeper", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.IRON_INGOT, 2));
        AtomicReference<ToolRun> set = new AtomicReference<>();

        steps(helper)
                // 金字塔有几层由信标自己每 80 刻数一次:等它数出来再叫她去定
                .thenWaitUntil(() -> helper.assertTrue(beaconData(helper, beacon).getInt("Levels") == 1,
                        "the beacon has not counted its pyramid yet"))
                .thenExecute(() -> set.set(lua(companion, "local b = minecraft.beacon_set(" + xyz(beacon)
                        + ", \"iron_ingot\", \"haste\")\nreturn b.primary .. \"/\" .. b.levels")))
                .thenWaitUntil(() -> {
                    helper.assertTrue(set.get().done(), "the program has not finished");
                    helper.assertTrue(set.get().ranToTheEnd() && set.get().receipt().contains("haste/1"),
                            "set did not hand back haste on one level: " + set.get().receipt());
                    // 这一代信标存的主效果是效果的数字编号("Primary")
                    helper.assertTrue(beaconData(helper, beacon).getInt("Primary") == MobEffect.getId(MobEffects.DIG_SPEED),
                            "the beacon's primary effect is " + beaconData(helper, beacon).getInt("Primary"));
                    helper.assertTrue(companion.getInventory().countItem(Items.IRON_INGOT) == 1,
                            "she carries " + companion.getInventory().countItem(Items.IRON_INGOT) + " ingots, not 1");
                    helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the beacon was left open");
                })
                .thenExecute(() -> CompanionFactory.despawn(helper.getLevel().getServer(), companion))
                .thenSucceed();
    }

    /** 一座信标存下来的数据:层数({@code Levels})与主副效果。 */
    private static net.minecraft.nbt.CompoundTag beaconData(GameTestHelper helper, BlockPos beacon) {
        return helper.getLevel().getBlockEntity(beacon).saveWithoutMetadata();
    }

    /**
     * 讲台:读书(三页,翻在第一页),翻到第三页,再读一遍(翻在第三页,讲台记着),把书取下来。书进了她的背包,讲台空了,界面合上。
     */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void lectern_read_page_and_take_work_on_the_book(GameTestHelper helper) {
        BlockPos lectern = place(helper, new BlockPos(5, 2, 4), Blocks.LECTERN);
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        net.minecraft.nbt.CompoundTag content = book.getOrCreateTag();
        content.putString("title", "Tale");
        content.putString("author", "someone");
        net.minecraft.nbt.ListTag pages = new net.minecraft.nbt.ListTag();
        pages.add(page("one"));
        pages.add(page("two"));
        pages.add(page("three"));
        content.put("pages", pages);
        net.minecraft.world.level.block.LecternBlock.tryPlaceBook(null, helper.getLevel(), lectern,
                helper.getLevel().getBlockState(lectern), book);
        NumenPlayer companion = spawnAt(helper, "gametest_reader", new BlockPos(3, 2, 4), false);
        ToolRun run = lua(companion, "local l = " + xyz(lectern) + "\nlocal a = minecraft.lectern_read(l)\n"
                + "local p = minecraft.lectern_page(l, 3)\nlocal b = minecraft.lectern_read(l)\nlocal t = minecraft.lectern_take(l)\n"
                + "return #a.book.pages .. \"/\" .. a.page .. \"/\" .. a.book.pages[2] .. \"/\" .. p .. \"/\" .. b.page "
                + ".. \"/\" .. t.title");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("3/1/two/3/3/Tale"),
                    "read, page and take did not hand back the book and its pages: " + run.receipt());
            helper.assertTrue(companion.getInventory().countItem(Items.WRITTEN_BOOK) == 1, "she did not take the book");
            helper.assertTrue(!helper.getLevel().getBlockState(lectern)
                    .getValue(net.minecraft.world.level.block.LecternBlock.HAS_BOOK), "the lectern still has the book");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the lectern was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    private static net.minecraft.nbt.StringTag page(String text) {
        return net.minecraft.nbt.StringTag.valueOf(net.minecraft.network.chat.Component.Serializer.toJson(
                net.minecraft.network.chat.Component.literal(text)));
    }

    /** 在点名的工作台上合:八块木板在那张台的 3x3 格里合出一口箱子(她自己的 2x2 装不下这条配方),界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void craft_at_a_named_table_uses_its_grid_and_closes_it(GameTestHelper helper) {
        BlockPos table = place(helper, new BlockPos(5, 2, 4), Blocks.CRAFTING_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_carpenter", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.OAK_PLANKS, 8));
        ToolRun craft = lua(companion, "minecraft.craft(\"minecraft:chest\", {at = " + xyz(table) + "})");

        succeedWhen(helper, () -> {
            helper.assertTrue(craft.done(), "inv craft has not finished");
            helper.assertTrue(craft.succeeded() && Long.valueOf(1).equals(craft.field("crafted")),
                    "inv craft at the table did not report one chest: " + craft.outcome());
            helper.assertTrue(companion.getInventory().countItem(Items.CHEST) == 1
                            && companion.getInventory().countItem(Items.OAK_PLANKS) == 0,
                    "the inventory does not hold the chest with the planks spent");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the crafting table was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /**
     * 酿造台的四件事各说各的格:三瓶水进三个瓶格,地狱疣进材料格,一撮烈焰粉进燃料格;不等酿完就把瓶子取出来——三瓶回到她手里,
     * 地狱疣留在材料格,烈焰粉少了一撮,界面合上。
     */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void brewing_bottles_ingredient_and_fuel_land_in_their_own_slots(GameTestHelper helper) {
        BlockPos stand = place(helper, new BlockPos(5, 2, 4), Blocks.BREWING_STAND);
        NumenPlayer companion = spawnAt(helper, "gametest_brewer", new BlockPos(3, 2, 4), false);
        for (int i = 0; i < 3; i++) {
            companion.getInventory().add(net.minecraft.world.item.alchemy.PotionUtils.setPotion(new ItemStack(Items.POTION),
                    net.minecraft.world.item.alchemy.Potions.WATER));
        }
        companion.getInventory().add(new ItemStack(Items.NETHER_WART));
        companion.getInventory().add(new ItemStack(Items.BLAZE_POWDER, 2));
        ToolRun run = lua(companion, "local s = " + xyz(stand) + "\nlocal b = minecraft.brewing_bottles(s, \"potion\")\n"
                + "local i = minecraft.brewing_ingredient(s, \"nether_wart\")\nlocal f = minecraft.brewing_fuel(s, 1)\n"
                + "local t = minecraft.brewing_take(s)\n"
                + "return b .. \"/\" .. i .. \"/\" .. f .. \"/\" .. #t .. \"/\" .. t[1].item .. \"/\" .. t[1].count");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("3/1/1/1/minecraft:potion/3"),
                    "the four calls did not hand back 3, 1, 1 and the three bottles: " + run.receipt());
            var box = (net.minecraft.world.level.block.entity.BrewingStandBlockEntity) helper.getLevel().getBlockEntity(stand);
            helper.assertTrue(box.getItem(0).isEmpty() && box.getItem(1).isEmpty() && box.getItem(2).isEmpty()
                            && box.getItem(3).is(Items.NETHER_WART),
                    "the stand holds " + box.getItem(0) + ", " + box.getItem(1) + ", " + box.getItem(2)
                            + " and " + box.getItem(3) + " as its ingredient");
            helper.assertTrue(companion.getInventory().countItem(Items.POTION) == 3
                            && companion.getInventory().countItem(Items.BLAZE_POWDER) == 1
                            && companion.getInventory().countItem(Items.NETHER_WART) == 0,
                    "she carries " + companion.getInventory().countItem(Items.POTION) + " bottles and "
                            + companion.getInventory().countItem(Items.BLAZE_POWDER) + " blaze powder");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the brewing stand was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 锻造台:升级模板、钻石剑、下界合金锭做出下界合金剑。剑到手,三样各用掉一件,界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void smithing_forge_makes_the_item_from_its_three_inputs(GameTestHelper helper) {
        BlockPos table = place(helper, new BlockPos(5, 2, 4), Blocks.SMITHING_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_forger", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE));
        companion.getInventory().add(new ItemStack(Items.DIAMOND_SWORD));
        companion.getInventory().add(new ItemStack(Items.NETHERITE_INGOT));
        ToolRun forge = lua(companion, "return minecraft.smithing_forge(" + xyz(table)
                + ", \"netherite_upgrade_smithing_template\", \"diamond_sword\", \"netherite_ingot\").item");

        succeedWhen(helper, () -> {
            helper.assertTrue(forge.done(), "the program has not finished");
            helper.assertTrue(forge.ranToTheEnd() && forge.receipt().contains("minecraft:netherite_sword"),
                    "forge did not hand back a netherite sword: " + forge.receipt());
            helper.assertTrue(companion.getInventory().countItem(Items.NETHERITE_SWORD) == 1
                            && companion.getInventory().countItem(Items.DIAMOND_SWORD) == 0
                            && companion.getInventory().countItem(Items.NETHERITE_INGOT) == 0
                            && companion.getInventory().countItem(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 0,
                    "she does not carry the netherite sword with the three inputs spent");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the smithing table was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /**
     * 砂轮的两件事:磨掉一把附魔钻石剑的附魔,把两把用旧的铁镐并成一把。剑没了附魔,镐只剩一把、损耗比原来的少,界面合上。
     */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void grindstone_disenchant_and_repair_take_the_result(GameTestHelper helper) {
        BlockPos grindstone = place(helper, new BlockPos(5, 2, 4), Blocks.GRINDSTONE);
        NumenPlayer companion = spawnAt(helper, "gametest_grinder", new BlockPos(3, 2, 4), false);
        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.enchant(net.minecraft.world.item.enchantment.Enchantments.SHARPNESS, 3);
        companion.getInventory().add(sword);
        for (int i = 0; i < 2; i++) {
            ItemStack worn = new ItemStack(Items.IRON_PICKAXE);
            worn.setDamageValue(150);
            companion.getInventory().add(worn);
        }
        ToolRun run = lua(companion, "local g = " + xyz(grindstone) + "\n"
                + "local d = minecraft.grindstone_disenchant(g, \"diamond_sword\")\n"
                + "local r = minecraft.grindstone_repair(g, \"iron_pickaxe\", \"iron_pickaxe\")\n"
                + "return d.item .. \"/\" .. r.item .. \"/\" .. r.count");

        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "the program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("minecraft:diamond_sword/minecraft:iron_pickaxe/1"),
                    "disenchant and repair did not hand back the sword and one pickaxe: " + run.receipt());
            var plain = companion.getInventory().items.stream().filter(it -> it.is(Items.DIAMOND_SWORD)).findFirst();
            helper.assertTrue(plain.isPresent() && !plain.get().isEnchanted(), "the sword is still enchanted");
            var picks = companion.getInventory().items.stream().filter(it -> it.is(Items.IRON_PICKAXE)).toList();
            helper.assertTrue(picks.size() == 1 && picks.get(0).getDamageValue() < 150,
                    "the two pickaxes did not become one repaired pickaxe: " + picks);
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the grindstone was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 制图台:一张地图加一张纸放大一级。她手里的地图比例尺大了一级,纸用掉,界面合上。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void cartography_extend_makes_the_map_one_scale_larger(GameTestHelper helper) {
        BlockPos table = place(helper, new BlockPos(5, 2, 4), Blocks.CARTOGRAPHY_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_mapper", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(net.minecraft.world.item.MapItem.create(helper.getLevel(), table.getX(), table.getZ(),
                (byte) 0, true, false));
        companion.getInventory().add(new ItemStack(Items.PAPER));
        ToolRun extend = lua(companion, "local m = minecraft.cartography_extend(" + xyz(table)
                + ", \"filled_map\")\nreturn m.item .. \"/\" .. m.count");

        succeedWhen(helper, () -> {
            helper.assertTrue(extend.done(), "the program has not finished");
            helper.assertTrue(extend.ranToTheEnd() && extend.receipt().contains("minecraft:filled_map/1"),
                    "extend did not hand back one map: " + extend.receipt());
            var map = companion.getInventory().items.stream().filter(it -> it.is(Items.FILLED_MAP)).findFirst();
            var data = map.map(it -> net.minecraft.world.item.MapItem.getSavedData(it, helper.getLevel())).orElse(null);
            helper.assertTrue(data != null && data.scale == 1, "her map is not at scale 1");
            helper.assertTrue(companion.getInventory().countItem(Items.PAPER) == 0, "the paper was not used");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "the cartography table was left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 专用箱规则双向搬运，带名字的一叠留在原处。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void stock_routes_move_only_plain_stacks(GameTestHelper helper) {
        BlockPos store = place(helper, new BlockPos(5, 2, 4), Blocks.BARREL);
        NumenPlayer companion = spawnAt(helper, "gametest_stock", new BlockPos(3, 2, 4), false);
        var inventory = companion.getInventory();
        inventory.add(new ItemStack(Items.BREAD, 7));
        inventory.add(new ItemStack(Items.BREAD, 2).setHoverName(net.minecraft.network.chat.Component.literal("gift")));
        ToolRun run = lua(companion, """
                local chest = %s
                minecraft.stock_rule("bread", chest, 2)
                local a = minecraft.sort_stock()
                minecraft.stock_rule("bread", chest, 4)
                local b = minecraft.sort_stock()
                local c = minecraft.sort_stock()
                minecraft.forget_stock("bread")
                return a[1].put .. "/" .. b[1].took .. "/" .. #c
                """.formatted(xyz(store)));
        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "stock program has not finished");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("5/2/0"), "unexpected transfer: " + run.receipt());
            helper.assertTrue(inventory.countItem(Items.BREAD) == 6, "backpack balance is wrong");
            helper.assertTrue(inventory.items.stream().anyMatch(s -> s.is(Items.BREAD) && s.hasCustomHoverName()
                    && s.getCount() == 2), "named bread was deposited");
            var barrel = (net.minecraft.world.Container) helper.getLevel().getBlockEntity(store);
            helper.assertTrue(barrel != null && barrel.countItem(Items.BREAD) == 3, "wrong number left in barrel");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "barrel left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 同一工单中途退出、接续、再跑，成品与余料各只交付一次。 */
    @GameTest(template = "floor16", timeoutTicks = 500, batch = "numen_station")
    public static void order_resumes_armor_and_deposits_only_the_remainder(GameTestHelper helper) {
        BlockPos chest = place(helper, new BlockPos(5, 2, 4), Blocks.BARREL);
        BlockPos bench = place(helper, new BlockPos(3, 2, 6), Blocks.CRAFTING_TABLE);
        NumenPlayer companion = spawnAt(helper, "gametest_order", new BlockPos(3, 2, 4), false);
        var inv = companion.getInventory();
        inv.add(new ItemStack(Items.IRON_INGOT, 32));
        ToolRun run = lua(companion, """
                local products = {"iron_helmet","iron_chestplate","iron_leggings","iron_boots"}
                local q = minecraft.queue_order("east", "iron_ingot", 32, products, %s, {bench=%s})
                local a = minecraft.run_order("east",2)
                local b = minecraft.run_order("east",8)
                local c = minecraft.run_order("east",8)
                local review = minecraft.inspect_order("east")
                return q.cost .. "/" .. a.review.order.made .. "/" .. b.action .. "/" .. c.action
                  .. "/" .. review.order.put .. "/" .. tostring(review.verified)
                """.formatted(xyz(chest), xyz(bench)));
        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "order still running");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("24/2/done/done/8/true"),
                    "order receipt: " + run.receipt());
            for (var item : java.util.List.of(Items.IRON_HELMET, Items.IRON_CHESTPLATE,
                    Items.IRON_LEGGINGS, Items.IRON_BOOTS)) {
                helper.assertTrue(inv.countItem(item) == 1, "wrong armor count for " + item);
            }
            helper.assertTrue(inv.countItem(Items.IRON_INGOT) == 0, "unexpected iron in pack");
            var barrel = (net.minecraft.world.Container) helper.getLevel().getBlockEntity(chest);
            helper.assertTrue(barrel != null && barrel.countItem(Items.IRON_INGOT) == 8, "wrong iron in barrel");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "container left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 31 锭从授权库取，最后 1 锭由专用炉冶炼。目标箱已有的 3 锭不能算作交货。 */
    @GameTest(template = "floor16", timeoutTicks = 900, batch = "numen_station")
    public static void order_combines_stock_and_furnace_without_duplicate_delivery(GameTestHelper helper) {
        BlockPos source = place(helper, new BlockPos(2, 2, 4), Blocks.BARREL);
        BlockPos chest = place(helper, new BlockPos(5, 2, 4), Blocks.BARREL);
        BlockPos furnace = place(helper, new BlockPos(3, 2, 2), Blocks.FURNACE);
        BlockPos bench = place(helper, new BlockPos(3, 2, 6), Blocks.CRAFTING_TABLE);
        var stock = (net.minecraft.world.Container) helper.getLevel().getBlockEntity(source);
        var target = (net.minecraft.world.Container) helper.getLevel().getBlockEntity(chest);
        stock.setItem(0, new ItemStack(Items.IRON_INGOT, 31));
        target.setItem(0, new ItemStack(Items.IRON_INGOT, 3));
        var companion = spawnAt(helper, "gt_order_smelt", new BlockPos(3, 2, 4), false);
        var inv = companion.getInventory();
        inv.add(new ItemStack(Items.RAW_IRON));
        inv.add(new ItemStack(Items.COAL));
        ToolRun run = lua(companion, """
                minecraft.stock_rule("iron_ingot", %s, 1)
                local armor = {"iron_helmet","iron_chestplate","iron_leggings","iron_boots"}
                minecraft.queue_order("batch", "iron_ingot", 32, armor, %s, {bench=%s, furnace=%s, stock=true})
                local progress = minecraft.run_order("batch", 3)
                local done = minecraft.run_order("batch", 16)
                local confirm = minecraft.run_order("batch", 1)
                return progress.action .. "/" .. done.action .. "/" .. confirm.review.order.put
                    .. "/" .. tostring(confirm.review.verified)
                """.formatted(xyz(source), xyz(chest), xyz(bench), xyz(furnace)));
        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "supply and smelt still running");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("wait/done/8/true"), "supply and smelt: " + run.receipt());
            helper.assertTrue(stock.isEmpty() && target.countItem(Items.IRON_INGOT) == 11, "wrong net delivery");
            for (var piece : java.util.List.of(Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS)) {
                helper.assertTrue(inv.countItem(piece) == 1, "wrong product count for " + piece);
            }
            helper.assertTrue(inv.countItem(Items.RAW_IRON) + inv.countItem(Items.IRON_INGOT)
                    + inv.countItem(Items.COAL) == 0, "unexpected materials left over");
            helper.assertTrue(companion.containerMenu == companion.inventoryMenu, "station left open");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }

    /** 维修工程只能补空缺，原图和被占用的格子保持原样。 */
    @GameTest(template = "floor16", timeoutTicks = 300, batch = "numen_station")
    public static void project_preview_and_repair_leave_occupied_cells_intact(GameTestHelper helper) {
        BlockPos stone = place(helper, new BlockPos(5, 2, 4), Blocks.STONE);
        BlockPos empty = stone.east();
        NumenPlayer companion = spawnAt(helper, "gametest_patch", new BlockPos(3, 2, 4), false);
        companion.getInventory().add(new ItemStack(Items.COBBLESTONE,2));
        ToolRun run = lua(companion, """
                local a,b = %s,%s
                minecraft.plan_build("wall",{{name="cobblestone",pos=a},{name="cobblestone",pos=b}})
                local before = minecraft.preview_project("wall")
                local patch = minecraft.plan_repair("wall","patch",b,a)
                local done = minecraft.run_project("patch")
                local after = minecraft.preview_project("wall")
                return before.occupied .. "/" .. before.missing .. "/" .. patch.total .. "/"
                    .. tostring(done.project.finished) .. "/" .. after.actual .. "/" .. after.project.completed
                """.formatted(xyz(stone), xyz(empty)));
        succeedWhen(helper, () -> {
            helper.assertTrue(run.done(), "repair still running");
            helper.assertTrue(run.ranToTheEnd() && run.receipt().contains("1/1/1/true/1/0"), "repair: " + run.receipt());
            helper.assertTrue(helper.getLevel().getBlockState(stone).is(Blocks.STONE), "original replaced");
            helper.assertTrue(helper.getLevel().getBlockState(empty).is(Blocks.COBBLESTONE), "missing repair");
            helper.assertTrue(companion.getInventory().countItem(Items.COBBLESTONE) == 1, "wrong material cost");
            CompanionFactory.despawn(helper.getLevel().getServer(), companion);
        });
    }
}
