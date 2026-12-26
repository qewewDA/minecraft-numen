package com.dwinovo.numen.plugins.jei;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IngredientIdsTest {
    @Test void differentModsWithTheSamePathStayDistinct() {
        assertEquals("a:milk", IngredientIds.label("a", "milk", false));
        assertEquals("b:milk", IngredientIds.label("b", "milk", false));
        assertEquals("milk", IngredientIds.label("minecraft", "milk", false));
        assertEquals("minecraft:milk", IngredientIds.label("minecraft", "milk", true));
    }

    @Test void alternativesAreGroupedWithinOneSlotAndBounded() {
        assertEquals("", IngredientIds.slot(java.util.stream.Stream.empty()));
        assertEquals("iron_ingot", IngredientIds.slot(java.util.stream.Stream.of("iron_ingot", "iron_ingot")));
        assertEquals("(a:ore or b:ore)", IngredientIds.slot(java.util.stream.Stream.of("a:ore","b:ore")));
        assertEquals("(0 or 1 or 2 or 3 or 4 or 5 or 6 or 7 or more)",
                IngredientIds.slot(java.util.stream.Stream.iterate(0, i -> i+1).map(Object::toString)));
    }

}
