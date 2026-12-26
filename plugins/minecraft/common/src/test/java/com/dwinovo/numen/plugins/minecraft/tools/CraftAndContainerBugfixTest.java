package com.dwinovo.numen.plugins.minecraft.tools;

import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.sdk.CellOrEntity;
import com.dwinovo.numen.api.sdk.StackRef;
import com.dwinovo.numen.plugins.minecraft.tools.station.ContainerApi;
import com.dwinovo.numen.plugins.minecraft.tools.station.FurnaceApi;
import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.ShapedRecipe;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 合成批算、NBT 语义、超大配方文案以及工作站件数校验的回归单测。 */
@Tag("mc")
class CraftAndContainerBugfixTest {

    private static boolean booted;

    @BeforeAll
    static void boot() {
        try {
            net.minecraft.SharedConstants.tryDetectVersion();
            net.minecraft.server.Bootstrap.bootStrap();
            booted = true;
        } catch (Throwable t) {
            booted = false;
        }
    }

    private static Stacks.Kind kind(ItemStack stack, int count) {
        return new Stacks.Kind(stack.copyWithCount(1), count);
    }

    /** 共享同一叠材料的配方(如 2 橡木板做木棍,想合 2 批):不能误判成 0,并应算出最大可行批次。 */
    @Test
    void sharedIngredientsDoNotReturnZero() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient planks = Ingredient.of(Items.OAK_PLANKS);
        List<Ingredient> sticksRecipe = List.of(planks, planks);

        assertEquals(1, CraftOps.feasibleBatch(sticksRecipe, List.of(kind(new ItemStack(Items.OAK_PLANKS), 2)), 2));
        assertEquals(2, CraftOps.feasibleBatch(sticksRecipe, List.of(kind(new ItemStack(Items.OAK_PLANKS), 4)), 3));
        assertEquals(0, CraftOps.feasibleBatch(sticksRecipe, List.of(kind(new ItemStack(Items.OAK_PLANKS), 1)), 1));
    }

    /** 交叠配方(一格要任意木板、一格只要橡木板)且各有 1 块:二分图匹配能找出 [白桦, 橡木] 分配。 */
    @Test
    void overlappingIngredientsUseBacktrackingMatching() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient anyPlank = Ingredient.of(Items.OAK_PLANKS, Items.BIRCH_PLANKS);
        Ingredient onlyOak = Ingredient.of(Items.OAK_PLANKS);
        List<Stacks.Kind> pool = List.of(
                kind(new ItemStack(Items.OAK_PLANKS), 1),
                kind(new ItemStack(Items.BIRCH_PLANKS), 1));

        assertEquals(1, CraftOps.feasibleBatch(List.of(anyPlank, onlyOak), pool, 1));
    }

    /** 不可堆叠物品即使有多份,单格上限仍为 1。 */
    @Test
    void respectsMaxStackSizeForBatch() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient milk = Ingredient.of(Items.MILK_BUCKET);
        assertEquals(1, CraftOps.feasibleBatch(List.of(milk), List.of(kind(new ItemStack(Items.MILK_BUCKET), 3)), 3));
    }

    /** 配方池按 NBT 区分堆叠种类:普通与带标签的木棍不能并成同一格,但在双格配方中可各占一格。 */
    @Test
    void respectsDistinctNbtStacksInBatchMatching() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        ItemStack plain = new ItemStack(Items.STICK);
        ItemStack tagged = new ItemStack(Items.STICK);
        tagged.getOrCreateTag().putInt("numen_test_tag", 1);
        Ingredient stick = Ingredient.of(Items.STICK);

        List<Stacks.Kind> mixed = List.of(kind(plain, 1), kind(tagged, 1));
        assertEquals(1, CraftOps.feasibleBatch(List.of(stick), mixed, 2));
        assertEquals(1, CraftOps.feasibleBatch(List.of(stick, stick), mixed, 2));
        assertEquals(0, CraftOps.feasibleBatch(List.of(stick, stick), List.of(kind(plain, 1)), 1));
        assertTrue(CraftOps.missingFor(List.of(stick, stick), List.of(kind(plain, 1))).isEmpty() == false);
    }

    /** Ingredient.getItems() 里出现重复 Item 时,missingFor 不能重复累计存量。 */
    @Test
    void missingForDoesNotDoubleCountDuplicateIngredientItems() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient dup = Ingredient.of(new ItemStack(Items.POTION), new ItemStack(Items.POTION));
        List<String> missing = CraftOps.missingFor(List.of(dup, dup), List.of(kind(new ItemStack(Items.POTION), 1)));
        assertEquals(List.of("2x potion (have 1)"), missing);
    }

    /** 大于 3x3 的配方不能说出 "0x0 grid"。 */
    @Test
    void gridTooSmallReportsOverSizedRecipeWithoutZeroByZero() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient p = Ingredient.of(Items.OAK_PLANKS);
        NonNullList<Ingredient> cells = NonNullList.withSize(16, p);
        ShapedRecipe fourByFour = new ShapedRecipe(new ResourceLocation("numen", "huge"), "",
                CraftingBookCategory.MISC, 4, 4, cells, new ItemStack(Items.CHEST));

        String msg = CraftOps.gridTooSmall(fourByFour, "huge", 3, 3);
        assertNotNull(msg);
        assertFalse(msg.contains("0x0"), msg);
        assertTrue(msg.contains("larger than 3x3"), msg);
    }

    /** 存量合计极大时不能发生 int 溢出。 */
    @Test
    void feasibleBatchHandlesLargeCountsWithoutOverflow() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        Ingredient planks = Ingredient.of(Items.OAK_PLANKS);
        List<Stacks.Kind> huge = List.of(
                kind(new ItemStack(Items.OAK_PLANKS), Integer.MAX_VALUE),
                kind(new ItemStack(Items.OAK_PLANKS), Integer.MAX_VALUE));
        assertEquals(64, CraftOps.feasibleBatch(List.of(planks, planks), huge, 64));
    }

    /** 熔炉与容器入口在 count < 1 时必须当场按 BAD_ARGUMENT 退回。 */
    @Test
    void furnaceAndContainerRejectNonPositiveCount() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        CellOrEntity box = new CellOrEntity(BlockPos.ZERO, null);

        ApiError fIn = assertThrows(ApiError.class, () -> FurnaceApi.furnaceInput(
                null, new FurnaceApi.Load(BlockPos.ZERO, StackRef.of(Items.RAW_IRON), Optional.of(0))));
        assertEquals(ErrorKind.BAD_ARGUMENT, fIn.kind());

        ApiError fFuel = assertThrows(ApiError.class, () -> FurnaceApi.furnaceFuel(
                null, new FurnaceApi.Load(BlockPos.ZERO, StackRef.of(Items.COAL), Optional.of(-2))));
        assertEquals(ErrorKind.BAD_ARGUMENT, fFuel.kind());

        ApiError put = assertThrows(ApiError.class, () -> ContainerApi.put(
                null, new ContainerApi.Put(box, StackRef.of(Items.COBBLESTONE), Optional.of(0))));
        assertEquals(ErrorKind.BAD_ARGUMENT, put.kind());

        ApiError take = assertThrows(ApiError.class, () -> ContainerApi.take(
                null, new ContainerApi.Take(box, Items.COBBLESTONE, Optional.of(-1))));
        assertEquals(ErrorKind.BAD_ARGUMENT, take.kind());
    }
}
