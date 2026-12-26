package com.dwinovo.numen.plugins.minecraft.task;

import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.plugins.minecraft.task.base.InReachTask;
import com.dwinovo.numen.plugins.minecraft.task.base.Precondition;
import com.dwinovo.numen.plugins.minecraft.task.inventory.EatCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.wait.WatchCompanionTask;
import com.dwinovo.numen.plugins.minecraft.tools.CraftOps;
import com.dwinovo.numen.plugins.minecraft.tools.MenuOps;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for inventory, build, watch, craft, menu, and reach bug fixes.
 */
@Tag("mc")
class InvAndBuildBugfixTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void eatRefusalAllowsDrinkablesAndRejectsEmptyContainers() throws Exception {
        Method refusal = EatCompanionTask.class.getDeclaredMethod(
                "refusal", boolean.class, int.class, Item.class, String.class);
        refusal.setAccessible(true);

        assertNull(refusal.invoke(null, true, 1, Items.POTION, "potion"));
        assertNull(refusal.invoke(null, true, 1, Items.MILK_BUCKET, "milk_bucket"));
        assertNull(refusal.invoke(null, true, 1, Items.HONEY_BOTTLE, "honey_bottle"));

        Precondition.Failure bottle = (Precondition.Failure) refusal.invoke(null, true, 1, Items.GLASS_BOTTLE, "glass_bottle");
        assertNotNull(bottle);
        assertEquals("glass_bottle can't be eaten or drunk", bottle.message());

        Precondition.Failure bucket = (Precondition.Failure) refusal.invoke(null, true, 1, Items.BUCKET, "bucket");
        assertNotNull(bucket);
        assertEquals("bucket can't be eaten or drunk", bucket.message());
    }

    @Test
    void watchHoldsHandlesNullValuesWithoutNpe() throws Exception {
        Method holds = WatchCompanionTask.class.getDeclaredMethod("holds", Object.class, Object.class);
        holds.setAccessible(true);

        assertTrue((boolean) holds.invoke(null, null, null));
        assertFalse((boolean) holds.invoke(null, null, "present"));
        assertFalse((boolean) holds.invoke(null, "wanted", null));

        Map<String, Object> wantNull = new HashMap<>();
        wantNull.put("flag", null);
        Map<String, Object> actualEmpty = new HashMap<>();
        Map<String, Object> actualValue = new HashMap<>();
        actualValue.put("flag", true);
        assertTrue((boolean) holds.invoke(null, wantNull, actualEmpty));
        assertFalse((boolean) holds.invoke(null, wantNull, actualValue));

        List<Object> listWithNull = Arrays.asList("a", null);
        assertTrue((boolean) holds.invoke(null, listWithNull, Arrays.asList("a", null)));
        assertFalse((boolean) holds.invoke(null, listWithNull, Arrays.asList("a", "b")));
    }

    @Test
    void buildFixturesShellCoversExactSixFacesWithoutDuplicates() throws Exception {
        Class<?> fixturesClass = Class.forName("com.dwinovo.numen.plugins.minecraft.task.build.BuildFixtures");
        Method forEachShellCell = fixturesClass.getDeclaredMethod(
                "forEachShellCell", BlockPos.class, BlockPos.class, Consumer.class);
        forEachShellCell.setAccessible(true);

        assertShellMatchesBruteForce(forEachShellCell, new BlockPos(10, 64, 10), new BlockPos(10, 64, 10));
        assertShellMatchesBruteForce(forEachShellCell, new BlockPos(0, 60, -2), new BlockPos(3, 62, 1));
    }

    private static void assertShellMatchesBruteForce(Method forEachShellCell, BlockPos min, BlockPos max) throws Exception {
        List<BlockPos> visited = new ArrayList<>();
        Consumer<BlockPos> collector = pos -> visited.add(pos.immutable());
        forEachShellCell.invoke(null, min, max, collector);

        Set<BlockPos> unique = new HashSet<>(visited);
        assertEquals(visited.size(), unique.size(), "outer shell iteration must not emit duplicates");

        Set<BlockPos> expected = new HashSet<>();
        for (BlockPos pos : BlockPos.betweenClosed(min.offset(-1, -1, -1), max.offset(1, 1, 1))) {
            if (pos.getX() < min.getX() || pos.getX() > max.getX()
                    || pos.getY() < min.getY() || pos.getY() > max.getY()
                    || pos.getZ() < min.getZ() || pos.getZ() > max.getZ()) {
                expected.add(pos.immutable());
            }
        }
        assertEquals(expected, unique);
    }

    @Test
    @SuppressWarnings("unchecked")
    void craftOpsUsesLongAccumulationWithoutOverflow() throws Exception {
        Method missingFor = CraftOps.class.getDeclaredMethod("missingFor", List.class, List.class);
        missingFor.setAccessible(true);
        Method itemTotals = CraftOps.class.getDeclaredMethod("itemTotals", List.class);
        itemTotals.setAccessible(true);

        ItemStack sample = new ItemStack(Items.IRON_INGOT);
        List<Stacks.Kind> hugePool = List.of(
                new Stacks.Kind(sample, Integer.MAX_VALUE),
                new Stacks.Kind(sample, 5));
        List<Ingredient> needThree = List.of(
                Ingredient.of(Items.IRON_INGOT),
                Ingredient.of(Items.IRON_INGOT),
                Ingredient.of(Items.IRON_INGOT));

        List<String> missing = (List<String>) missingFor.invoke(null, needThree, hugePool);
        assertTrue(missing.isEmpty(), "huge pool must not overflow int to negative: " + missing);

        Map<Item, Long> totals = (Map<Item, Long>) itemTotals.invoke(null, hugePool);
        assertEquals((long) Integer.MAX_VALUE + 5L, totals.get(Items.IRON_INGOT));
    }

    @Test
    void menuOpsDripIntoDoesNotGrabPartialStackFromNonPlaceableSlot() {
        SimpleContainer srcContainer = new SimpleContainer(1);
        srcContainer.setItem(0, new ItemStack(Items.IRON_INGOT, 5));
        SimpleContainer dstContainer = new SimpleContainer(1);

        List<String> clicks = new ArrayList<>();
        AbstractContainerMenu menu = new AbstractContainerMenu(null, 0) {
            {
                addSlot(new Slot(srcContainer, 0, 0, 0) {
                    @Override
                    public boolean mayPlace(ItemStack stack) {
                        return false;
                    }
                });
                addSlot(new Slot(dstContainer, 0, 18, 0));
            }

            @Override
            public void clicked(int slotId, int button, ClickType clickType, Player player) {
                clicks.add(slotId + ":" + button + ":" + clickType);
            }

            @Override
            public ItemStack quickMoveStack(Player player, int index) {
                return ItemStack.EMPTY;
            }

            @Override
            public boolean stillValid(Player player) {
                return true;
            }
        };

        MenuOps.dripInto(menu, null, 0, 1, 2);
        assertTrue(clicks.isEmpty(), "must not click non-placeable source slot for partial take");
        assertEquals(5, srcContainer.getItem(0).getCount());
        assertTrue(dstContainer.getItem(0).isEmpty());
        assertTrue(menu.getCarried().isEmpty());

        MenuOps.dripInto(menu, null, 0, 1, 0);
        assertTrue(clicks.isEmpty(), "count <= 0 must be a no-op");
    }

    @Test
    void inReachTaskCapsConsecutiveChaseRewalks() throws Exception {
        Field cap = InReachTask.class.getDeclaredField("MAX_CHASE_REWALKS");
        cap.setAccessible(true);
        int value = cap.getInt(null);
        assertTrue(value > 0 && value <= 16, "unexpected MAX_CHASE_REWALKS: " + value);
    }
}
