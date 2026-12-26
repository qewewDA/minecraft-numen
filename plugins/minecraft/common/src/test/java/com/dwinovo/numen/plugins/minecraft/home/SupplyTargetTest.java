package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.plugins.minecraft.NumenApiFixture;
import java.util.List;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("mc")
class SupplyTargetTest {
    @BeforeAll static void boot() { NumenApiFixture.install(); }

    @Test void aUsedSpareCountsOnceAndAWornOneNeedsReplacing() {
        var used = new ItemStack(Items.IRON_PICKAXE);
        used.setDamageValue(10);
        var worn = used.copy();
        worn.setDamageValue(worn.getMaxDamage() - 8);
        int usable = HomesteadApi.usableTools(List.of(used, worn, new ItemStack(Items.IRON_AXE),
                new ItemStack(Items.IRON_PICKAXE)), Items.IRON_PICKAXE);
        assertEquals(2, usable);
        assertEquals(2, HomesteadApi.plainTarget(3, usable, 1));
        assertEquals(0, HomesteadApi.plainTarget(1, usable, 1));
        assertEquals(0, HomesteadApi.plainTarget(0, usable, 1));
        assertEquals(3, HomesteadApi.plainTarget(3, 0, 0));
    }

    @Test void recoveryDoesNotCountOldStockOrConfuseDifferentNames() {
        var normal = new ItemStack(Items.BREAD, 4);
        var gift = new ItemStack(Items.BREAD, 2).setHoverName(net.minecraft.network.chat.Component.literal("gift"));
        var before = com.dwinovo.numen.api.entity.Stacks.kinds(List.of(normal, gift));
        normal.grow(3);
        gift.shrink(1);
        var named = new ItemStack(Items.IRON_HELMET).setHoverName(net.minecraft.network.chat.Component.literal("keepsake"));
        var gains = RecoveryApi.gains(before, List.of(normal,gift,named));
        assertEquals(2, gains.size());
        assertEquals(3, gains.get(0).count());
        assertEquals(false, gains.get(0).sample().hasCustomHoverName());
        assertEquals("keepsake", gains.get(1).sample().getHoverName().getString());
        assertEquals(1, gains.get(1).count());
    }

    @Test void surveyChecksTheActualBlockAndBothDoorAndBedHalves() {
        var door = net.minecraft.world.level.block.Blocks.OAK_DOOR.defaultBlockState();
        var top = door.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.DOUBLE_BLOCK_HALF,
                net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER);
        var bed = net.minecraft.world.level.block.Blocks.RED_BED.defaultBlockState();
        var head = bed.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.BED_PART,
                net.minecraft.world.level.block.state.properties.BedPart.HEAD);
        assertEquals(true, ProjectSurvey.matches(door,door,top));
        assertEquals(false, ProjectSurvey.matches(door,door,door));
        assertEquals(false, ProjectSurvey.matches(door,door,null));
        assertEquals(false, ProjectSurvey.matches(door,bed,top));
        assertEquals(true, ProjectSurvey.matches(bed,bed,head));
        assertEquals(false, ProjectSurvey.matches(bed,bed,bed));
    }
}
