package com.dwinovo.numen.plugins.minecraft.tools;

import com.dwinovo.numen.plugins.minecraft.Constants;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.plugins.minecraft.PlayerInv;

/**
 * 菜单点击原语。精确挪 N 个的"抓起-逐个右键-归还余数"序列此前在
 * transfer 与 craft 摆料里各抄一份,点击时序一旦分叉,两处的"精确
 * 数量"语义就会各自漂移——序列只此一份。
 */
public final class MenuOps {

    private MenuOps() {}

    /**
     * 从 {@code from} 抓起整叠,向 {@code to} 逐个放最多 {@code count} 次
     * (右键单放,自动合并/填充),余数放回 {@code from}。放的次数按实际
     * 抓起数钳制——光标一旦放空,多余的右键会反手抓起目标格的半叠。
     * 调用方自己核对落位数量:菜单可能拒收(装不下/槽位过滤)。
     */
    public static void dripInto(AbstractContainerMenu menu, Player who, int from, int to, int count) {
        if (count <= 0) {
            return;
        }
        // 非可放回槽位(如熔炉产物格)整叠抓起后余数塞不回去,只在整叠都能按要求取出时动手
        if (from >= 0 && from < menu.slots.size()) {
            Slot src = menu.slots.get(from);
            ItemStack inSrc = src.getItem();
            if (!inSrc.isEmpty() && count < inSrc.getCount() && !src.mayPlace(inSrc)) {
                return;
            }
        }
        menu.clicked(from, 0, ClickType.PICKUP, who);            // grab the stack
        int drops = Math.min(count, menu.getCarried().getCount());
        for (int i = 0; i < drops; i++) {
            menu.clicked(to, 1, ClickType.PICKUP, who);          // drop ONE (merges / fills)
        }
        if (!menu.getCarried().isEmpty()) {
            menu.clicked(from, 0, ClickType.PICKUP, who);        // return the remainder
        }
        if (!menu.getCarried().isEmpty() && !settleCarried(menu, who)) {
            Constants.LOG.warn("[numen-menu] remainder {} stayed on cursor after moving from slot {} to {}",
                    menu.getCarried(), from, to);
        }
    }

    /** 把光标上的物品先合进背包里同类未满格,再放进空格(只动 0–35 主格);光标已空返回 true。 */
    public static boolean settleCarried(AbstractContainerMenu menu, Player who) {
        if (menu.getCarried().isEmpty()) {
            return true;
        }
        for (Slot slot : menu.slots) {
            if (menu.getCarried().isEmpty()) {
                return true;
            }
            if (slot.container != who.getInventory()) {
                continue;
            }
            int containerSlot = slot.getContainerSlot();
            if (containerSlot < 0 || containerSlot >= PlayerInv.BUILDABLE_SLOTS) {
                continue;
            }
            ItemStack there = slot.getItem();
            if (!there.isEmpty() && Stacks.sameKind(there, menu.getCarried())
                    && there.getCount() < slot.getMaxStackSize(there)
                    && slot.mayPlace(menu.getCarried())) {
                menu.clicked(slot.index, 0, ClickType.PICKUP, who);
            }
        }
        if (menu.getCarried().isEmpty()) {
            return true;
        }
        for (Slot slot : menu.slots) {
            if (menu.getCarried().isEmpty()) {
                return true;
            }
            if (slot.container != who.getInventory()) {
                continue;
            }
            int containerSlot = slot.getContainerSlot();
            if (containerSlot < 0 || containerSlot >= PlayerInv.BUILDABLE_SLOTS) {
                continue;
            }
            if (slot.getItem().isEmpty() && slot.mayPlace(menu.getCarried())) {
                menu.clicked(slot.index, 0, ClickType.PICKUP, who);
            }
        }
        return menu.getCarried().isEmpty();
    }
}
