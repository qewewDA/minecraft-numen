package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.plugins.minecraft.build.Design;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Key;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Kind;
import com.dwinovo.numen.plugins.minecraft.home.ProjectBook.Route;
import com.dwinovo.numen.script.ApiError;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ProjectBookTest {
    private static final String HERE = "minecraft:overworld";
    private static final String ELSEWHERE = "minecraft:the_nether";
    private static final Key WALL = new Key(HERE, "围墙");
    private static final UUID FIRST = new UUID(0, 1);
    private static final UUID SECOND = new UUID(0, 2);
    private static final Route BREAD = new Route("minecraft:bread", new BlockPos(-100, 65, 8), "minecraft:chest", 8);

    private static List<Design.Cell> cells(int n) {
        return IntStream.range(0, n).mapToObj(i -> new Design.Cell(new BlockPos(i, 64, 0), "minecraft:stone")).toList();
    }

    @Test
    void concurrentWorkersKeepSeparateBatchesAndCountTheShortTailExactlyOnce() {
        var book = new ProjectBook();
        var p = book.create(WALL, Kind.BUILD, cells(33));
        assertEquals(0, p.reserve(FIRST));
        assertEquals(0, p.reserve(FIRST));
        assertEquals(1, p.reserve(SECOND));
        assertEquals(-1, p.reserve(new UUID(0, 3)));
        assertThrows(ApiError.class, () -> book.archive(WALL));
        assertFalse(book.confirm(p, FIRST, batch -> false));
        assertEquals(0, p.completed());
        assertTrue(book.confirm(p, SECOND, batch -> batch.equals(cells(33).subList(32, 33))));
        assertEquals(1, p.completed());
        assertThrows(ApiError.class, () -> book.confirm(p, SECOND, batch -> true));
        assertTrue(p.release(FIRST));
        assertFalse(p.release(FIRST));
        assertEquals(0, p.reserve(SECOND));
        assertTrue(book.confirm(p, SECOND, batch -> batch.size() == 32));
        assertEquals(33, p.completed());
        assertTrue(p.complete());
        assertEquals(-1, p.reserve(FIRST));
        book.archive(WALL);
        assertTrue(book.list(HERE).isEmpty());
    }

    @Test
    void restartPreservesVerifiedProgressAndRoutesButNeverStaleReservations() {
        var book = new ProjectBook();
        var p = book.create(WALL, Kind.DIG, cells(65));
        p.reserve(FIRST);
        p.reserve(SECOND);
        book.confirm(p, SECOND, batch -> true);
        book.route(HERE, BREAD);
        book.route(ELSEWHERE, new Route(BREAD.item(), BlockPos.ZERO, "minecraft:barrel", 0));
        book.create(new Key(ELSEWHERE, WALL.name()), Kind.BUILD, cells(1));
        var loaded = ProjectBook.load(book.save(new CompoundTag()));
        assertFalse(loaded.isDirty());
        assertEquals(1, loaded.list(HERE).size());
        assertEquals(Kind.BUILD, loaded.list(ELSEWHERE).get(0).kind);
        var after = loaded.project(WALL);
        assertEquals(Kind.DIG, after.kind);
        assertEquals(0, after.workers());
        assertEquals(32, after.completed());
        assertEquals(0, after.reserve(SECOND));
        assertEquals(2, after.reserve(FIRST));
        assertEquals(List.of(BREAD), loaded.routes(HERE));
        assertTrue(loaded.unroute(ELSEWHERE, BREAD.item()));
        assertFalse(loaded.unroute(ELSEWHERE, BREAD.item()));
        assertEquals(List.of(BREAD), loaded.routes(HERE));
        assertTrue(loaded.isDirty());
    }

    @Test
    void invalidPlansAndRulesDoNotChangeExistingEntries() {
        var book = new ProjectBook();
        var original = book.create(WALL, Kind.DIG, cells(1));
        var one = cells(1).get(0);
        var key = new Key(HERE, "duplicate");
        assertThrows(ApiError.class, () -> book.create(key, Kind.DIG, List.of(one, one)));
        assertThrows(ApiError.class, () -> book.create(key, Kind.DIG, cells(ProjectBook.MAX_CELLS + 1)));
        assertThrows(ApiError.class, () -> book.create(key, Kind.DIG, List.of()));
        assertThrows(ApiError.class, () -> book.create(WALL, Kind.BUILD, cells(3)));
        assertEquals(List.of(original), book.list(HERE));
        book.route(HERE, BREAD);
        for (int keep : List.of(-1, 257)) {
            assertThrows(ApiError.class, () -> book.route(HERE, new Route(BREAD.item(), BlockPos.ZERO, BREAD.container(), keep)));
        }
        assertEquals(List.of(BREAD), book.routes(HERE));
    }

    @Test
    void corruptOrFutureDataCannotBePartiallyReadOrOverwritten() {
        var book = new ProjectBook();
        book.create(WALL, Kind.BUILD, cells(3));
        book.route(HERE, BREAD);
        CompoundTag good = book.save(new CompoundTag());
        CompoundTag badBit = good.copy();
        badBit.getList("projects", Tag.TAG_COMPOUND).getCompound(0).putLongArray("done", new long[]{2});
        CompoundTag malformed = good.copy();
        malformed.getList("stock", Tag.TAG_COMPOUND).getCompound(0).remove("pos");
        CompoundTag future = good.copy();
        future.putInt("version", 999);
        for (CompoundTag tag : List.of(badBit, malformed, future, new CompoundTag())) {
            var loaded = ProjectBook.load(tag);
            assertFalse(loaded.isDirty());
            assertThrows(ApiError.class, () -> loaded.list(HERE));
            assertThrows(ApiError.class, () -> loaded.route(HERE, BREAD));
            assertThrows(ApiError.class, () -> loaded.save(new CompoundTag()));
            assertFalse(loaded.isDirty());
        }
    }
}
