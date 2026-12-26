package com.dwinovo.numen.plugins.minecraft.tools;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.BlastFurnaceMenu;
import net.minecraft.world.inventory.SmokerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeType;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.api.task.TaskApi;
import com.dwinovo.numen.api.task.Timers;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.LecternMenu;

import java.util.List;
import java.util.Optional;

/**
 * 在打开的界面里搬东西的点击:一次一步({@link Move}),整叠挪到另一边(像按住 Shift 点它),或往指定的一格里放几件。
 * 搬哪一格、搬几件由 {@code GuiItemsCompanionTask} 定。
 */
public final class ContainerOps {

    private ContainerOps() {}

    /** 分叠放入时，熔炉原料格连煤也接收。按原版快速移动的顺序先判能否烧制，再选燃料格。 */
    public static int[] furnaceSlots(AbstractContainerMenu menu, NumenPlayer her, Stacks.Which which) {
        if (!(menu instanceof AbstractFurnaceMenu)) {
            return null;
        }
        ItemStack stack = Stacks.pick(her.getInventory(), which).map(Stacks.Pick::sample).orElse(ItemStack.EMPTY);
        // 空桶只因湿海绵烘干接水才被原版燃料格放行,不是燃料,普通 put 不能往燃料格塞空桶
        if (stack.isEmpty() || stack.is(Items.BUCKET)
                || !menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).mayPlace(stack)) {
            return null;
        }
        var level = her.level();
        var recipes = level.getRecipeManager();
        var input = new SimpleContainer(stack);
        boolean cooks = menu instanceof BlastFurnaceMenu
                ? recipes.getRecipeFor(RecipeType.BLASTING, input, level).isPresent()
                : menu instanceof SmokerMenu
                ? recipes.getRecipeFor(RecipeType.SMOKING, input, level).isPresent()
                : recipes.getRecipeFor(RecipeType.SMELTING, input, level).isPresent();
        return cooks ? null : new int[] {AbstractFurnaceMenu.FUEL_SLOT};
    }

    /** 只给普通的 put 定回看提醒。minecraft.smelt 自己会等并取出产物，不经过这条路。 */
    public static String checkBack(ServerCall call, BlockPos cell, AbstractContainerMenu menu) {
        if (cell == null) {
            return null;
        }
        int seconds;
        String station;
        if (menu instanceof AbstractFurnaceMenu && menu.getSlot(0).hasItem()) {
            seconds = 10;
            station = "furnace";
        } else if (menu instanceof BrewingStandMenu && menu.getSlot(3).hasItem()
                && (menu.getSlot(0).hasItem() || menu.getSlot(1).hasItem() || menu.getSlot(2).hasItem())) {
            seconds = 20;
            station = "brewing stand";
        } else {
            return null;
        }
        String reason = "check the " + station + " at " + cell.toShortString() + " in "
                + call.her().level().dimension().location() + " and collect its output if ready";
        List<TaskApi.Timer> pending = TaskApi.tasks(call).timers();
        if (pending.stream().anyMatch(timer -> timer.reason().equals(reason))) {
            return "a reminder to check this " + station + " is already pending";
        }
        if (pending.size() >= Timers.MAX_PER_COMPANION) {
            return "no free timer; check the " + station + " in " + seconds + " seconds";
        }
        TaskApi.Timer reminder = TaskApi.timer(call, new TaskApi.SetTimer(reason, Optional.of(seconds)));
        return "timer " + reminder.timerId() + " will remind you to check this " + station + " in " + seconds + " seconds";
    }

    /**
     * 搬一步。
     *
     * @param to    放到哪一格;null 是整叠挪到另一边
     * @param count 往 {@code to} 里放几件;整叠挪到另一边时不用,是 null
     */
    public record Move(int from, Integer to, Integer count) {}

    /** 点下去,做这一步。搬没搬动、搬了几件由调用方读回来:界面可能不收(放不下、那一格不收这种东西)。 */
    public static void step(Move m, NumenPlayer self) {
        AbstractContainerMenu menu = self.containerMenu;
        if (m.to() != null) {
            MenuOps.dripInto(menu, self, m.from(), m.to(), m.count());
        } else if (menu instanceof LecternMenu) {
            // 讲台的书按住 Shift 点不出来:原版只认界面上"取书"那个钮
            self.packets().menuButton(LecternMenu.BUTTON_TAKE_BOOK);
        } else {
            menu.clicked(m.from(), 0, ClickType.QUICK_MOVE, self);
        }
    }
}
