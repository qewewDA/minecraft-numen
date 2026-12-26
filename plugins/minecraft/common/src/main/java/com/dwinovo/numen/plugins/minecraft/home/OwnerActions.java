package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.sdk.WorkControls;
import com.dwinovo.numen.api.entity.NumenPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import java.util.List;

/** 仍调用游戏插件原有的移动和容器函数。清单查询只读，不认领批次，也不结算订单。 */
public final class OwnerActions implements WorkControls.Commands {
    public static void install() {
        WorkControls.install(new OwnerActions());
    }

    @Override public WorkControls.Partner partner() {
        return new com.dwinovo.numen.plugins.minecraft.partner.SoloPartner();
    }

    @Override public String quickQuestion(String text) {
        return com.dwinovo.numen.plugins.minecraft.partner.QuickQuestions.match(text);
    }

    /** 和生产工单核对同一套实时配方，整套装备不写死原版耗材数。 */
    public static int armorCost(NumenPlayer her) {
        int total = 0;
        for (Item part : List.of(Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS))
            total += OrderApi.cost(her, Items.IRON_INGOT, part);
        return total;
    }

    public static List<Ingredient> inputs(NumenPlayer her, Item output) {
        return OrderApi.recipe(her, output);
    }

    public static void checkMaterials(NumenPlayer her, Item output) {
        OrderApi.plainIngredients(her, inputs(her, output));
    }

    public static int keepAt(NumenPlayer her, String item, BlockPos barrel) {
        return ProjectBook.forOwner(her).routes(HomesteadApi.dimension(her)).stream()
                .filter(r -> r.item().equals(item) && r.pos().equals(barrel) && r.container().equals("minecraft:barrel"))
                .mapToInt(ProjectBook.Route::keep).findFirst().orElse(-1);
    }

    @Override public String follow() {
        return "return minecraft.follow()";
    }

    @Override public String take(String item, int count, int x, int y, int z) {
        if (item == null || item.length() > 128 || !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || count < 1 || count > 64) throw new IllegalArgumentException("Invalid item or count");
        return "return minecraft.take({x=" + x + ",y=" + y + ",z=" + z + "},'" + item + "'," + count + ")";
    }

    @Override public String report() {
        return "return {orders=minecraft.orders(), stock=minecraft.stock_report(), projects=minecraft.projects(), "
                + "duties=numen.duties()}";
    }
}
