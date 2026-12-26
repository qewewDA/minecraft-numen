package com.dwinovo.numen.plugins.minecraft.act;

import com.dwinovo.numen.plugins.minecraft.NumenApiFixture;
import java.util.List;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@Tag("mc")
class BlockDiggerSpareTest {
    @BeforeAll static void boot() { NumenApiFixture.install(); }

    private static ItemStack pick(int remaining) {
        ItemStack stack = new ItemStack(Items.IRON_PICKAXE);
        stack.setDamageValue(stack.getMaxDamage() - remaining);
        return stack;
    }

    @Test void preservesExactDataAndDoesNotMutateEitherStack() {
        ItemStack worn = pick(8);
        ItemStack different = pick(50);
        different.getOrCreateTag().putString("custom", "keep");
        ItemStack spare = pick(9);
        assertEquals(3, BlockDigger.spareSlot(List.of(worn, different, pick(1), spare), 0));
        assertEquals(8, worn.getMaxDamage() - worn.getDamageValue());
        assertEquals(9, spare.getMaxDamage() - spare.getDamageValue());
        assertEquals(1, BlockDigger.spareSlot(List.of(spare, different), 1));
    }

    @Test void noChangeToBareHandOrAUniqueTool() {
        assertEquals(-1, BlockDigger.spareSlot(List.of(), -1));
        assertEquals(0, BlockDigger.spareSlot(List.of(pick(1), new ItemStack(Items.GOLDEN_PICKAXE)), 0));
        assertEquals(0, BlockDigger.spareSlot(List.of(pick(9), pick(250)), 0));
        assertEquals(1, BlockDigger.spareSlot(List.of(pick(2), new ItemStack(Items.IRON_PICKAXE)), 0));
        assertFalse(BlockDigger.worn(new ItemStack(Items.BREAD)));
    }
}
