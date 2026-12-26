package com.dwinovo.numen.plugins.minecraft.task.dig;

import com.dwinovo.numen.api.area.Cells;
import com.dwinovo.numen.api.entity.DigTime;
import com.dwinovo.numen.api.permission.Verdict;
import com.dwinovo.numen.api.sdk.Target;
import com.dwinovo.numen.plugins.minecraft.NumenApiFixture;
import com.dwinovo.numen.plugins.minecraft.nav.DigQuote;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.BodySnapshot;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Breath;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.CostModel;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Mobility;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Permit;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.TerrainPolicy;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Threats;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.WorldView;
import com.dwinovo.numen.plugins.minecraft.pathing.spec.BlockBans;
import com.dwinovo.numen.plugins.minecraft.pathing.spec.RouteSpec;
import com.dwinovo.numen.plugins.minecraft.pathing.world.BodyStats;
import com.dwinovo.numen.plugins.minecraft.tools.BlockActionOps;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.material.FluidState;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批量挖掘热路径单测:验证单次 {@link DigQuote#inspect}、球体整点三重循环、单遍聚合、目标去重优先级与区块缓存语义。
 */
@Tag("mc")
class DigHotpathTest {

    @BeforeAll
    static void boot() {
        NumenApiFixture.install();
    }

    private static BodySnapshot survivalBody() {
        BodyStats stats = new BodyStats(EntityDimensions.scalable(0.6F, 1.8F), 1.62, 0.6, 0.42, 0.08, 0.1, 4.5,
                false, false);
        return new BodySnapshot(stats, GameType.SURVIVAL, 20.0F, 3.0, 1.0, 20, 0.0, List.of(),
                new DigTime.Mining(0, 1.0, 0.2, -1, -1), new Breath(300, 300, 0.0, 0.0, false), Mobility.WALKER);
    }

    private static DigQuote quoteFor(RouteSpec spec, TerrainPolicy policy, WorldView view) {
        CostModel model = CostModel.of(spec, survivalBody(), policy, Optional::empty, Threats.NONE);
        return DigQuote.of(model, view);
    }

    @Test
    void digQuoteInspectUsesSingleAdmitDigAndMatchesLegacyMethods() {
        BlockPos pos = new BlockPos(0, 64, 0);
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
        FakeWorld world = new FakeWorld();
        world.set(pos, dirt);

        AtomicInteger calls = new AtomicInteger();
        DigQuote allowQuote = quoteFor(DigTaskRecord.TARGET_SPEC, (change, p, state, view) -> {
            calls.incrementAndGet();
            return Permit.ALLOW;
        }, world);
        DigQuote.Quote allow = allowQuote.inspect(pos, dirt);
        assertEquals(1, calls.get());
        assertTrue(allow.breakable());
        assertFalse(allow.asks());
        assertTrue(Double.isFinite(allow.cost()));
        assertNull(allow.refusal());
        assertEquals(allowQuote.breakable(pos, dirt), allow.breakable());
        assertEquals(allowQuote.asks(pos, dirt), allow.asks());
        DigQuote.Price allowPrice = allowQuote.price(pos, dirt);
        assertEquals(allowPrice.cost(), allow.cost());
        assertEquals(allowPrice.refusal(), allow.refusal());

        calls.set(0);
        DigQuote askQuote = quoteFor(DigTaskRecord.TARGET_SPEC, (change, p, state, view) -> {
            calls.incrementAndGet();
            return Permit.ask("consent-ticket");
        }, world);
        DigQuote.Quote ask = askQuote.inspect(pos, dirt);
        assertEquals(1, calls.get());
        assertTrue(ask.breakable());
        assertTrue(ask.asks());
        assertEquals(allow.cost() * DigTaskRecord.TARGET_SPEC.consentMultiplier(), ask.cost(), 1.0E-9);
        assertNull(ask.refusal());
        assertEquals(askQuote.asks(pos, dirt), ask.asks());
        assertEquals(askQuote.breakable(pos, dirt), ask.breakable());

        calls.set(0);
        Verdict deniedVerdict = Verdict.deny("protected zone");
        DigQuote denyQuote = quoteFor(DigTaskRecord.TARGET_SPEC, (change, p, state, view) -> {
            calls.incrementAndGet();
            return Permit.deny(deniedVerdict);
        }, world);
        DigQuote.Inspection denyInspection = denyQuote.inspectDetailed(pos, dirt);
        assertEquals(1, calls.get());
        DigQuote.Quote deny = denyInspection.quote();
        assertTrue(deny.breakable());
        assertFalse(deny.asks());
        assertEquals(Double.POSITIVE_INFINITY, deny.cost());
        assertSame(deniedVerdict, deny.refusal());
        assertEquals(deniedVerdict.reason(), denyInspection.refusedText());

        world.set(pos, bedrock);
        calls.set(0);
        DigQuote bedrockQuote = quoteFor(DigTaskRecord.TARGET_SPEC, (change, p, state, view) -> {
            calls.incrementAndGet();
            return Permit.ALLOW;
        }, world);
        DigQuote.Inspection bedrockInspection = bedrockQuote.inspectDetailed(pos, bedrock);
        assertEquals(0, calls.get());
        assertFalse(bedrockInspection.quote().breakable());
        assertFalse(bedrockInspection.quote().asks());
        assertEquals(Double.POSITIVE_INFINITY, bedrockInspection.quote().cost());
        assertNull(bedrockInspection.quote().refusal());
        assertNotNull(bedrockInspection.refusedText());

        world.set(pos, dirt);
        RouteSpec banned = DigTaskRecord.TARGET_SPEC.edit()
                .bans(new BlockBans(Set.of(Blocks.DIRT), Set.of(), Set.of()))
                .build();
        calls.set(0);
        DigQuote bannedQuote = quoteFor(banned, (change, p, state, view) -> {
            calls.incrementAndGet();
            return Permit.ALLOW;
        }, world);
        DigQuote.Inspection bannedInspection = bannedQuote.inspectDetailed(pos, dirt);
        assertEquals(0, calls.get());
        assertFalse(bannedInspection.quote().breakable());
        assertFalse(bannedInspection.quote().asks());
        assertEquals(Double.POSITIVE_INFINITY, bannedInspection.quote().cost());
        assertNull(bannedInspection.quote().refusal());
        assertNotNull(bannedInspection.refusedText());
    }

    @Test
    void sphereTripleLoopMatchesCellsSphereIncludingNegativeAndBoundary() {
        List<BlockPos> centers = List.of(new BlockPos(0, 0, 0), new BlockPos(-17, -64, -33));
        for (BlockPos center : centers) {
            Set<BlockPos> expected = new HashSet<>();
            Cells.sphere(center, 8).forEach((x, y, z, seen) -> expected.add(new BlockPos(x, y, z)));

            Set<BlockPos> actual = new HashSet<>();
            DigCompanionTask.forEachInSphere(center.getX(), center.getY(), center.getZ(), 8,
                    (x, y, z) -> actual.add(new BlockPos(x, y, z)));

            assertEquals(expected, actual);
            assertEquals(2109, actual.size());

            assertTrue(actual.contains(center.offset(8, 0, 0)));
            assertTrue(actual.contains(center.offset(-8, 0, 0)));
            assertTrue(actual.contains(center.offset(0, 8, 0)));
            assertTrue(actual.contains(center.offset(0, -8, 0)));
            assertTrue(actual.contains(center.offset(0, 0, 8)));
            assertTrue(actual.contains(center.offset(0, 0, -8)));
            assertTrue(actual.contains(center.offset(4, 4, 4)));
            assertFalse(actual.contains(center.offset(8, 1, 0)));
            assertFalse(actual.contains(center.offset(-8, 0, -1)));
            assertFalse(actual.contains(center.offset(5, 5, 4)));
        }
    }

    @Test
    void summarizeAggregatesSinglePassForEmptyReachableBeyondTiesAndExtremeCoords() {
        BlockPos origin = new BlockPos(0, 64, 0);

        DigCompanionTask.ReachSummary empty = DigCompanionTask.summarize(List.of(), origin, p -> false);
        assertEquals(0, empty.left());
        assertEquals(0, empty.beyond());
        assertNull(empty.nearestBeyond());

        List<BlockPos> nearOnly = List.of(new BlockPos(1, 64, 0), new BlockPos(2, 64, 0));
        DigCompanionTask.ReachSummary allInReach = DigCompanionTask.summarize(nearOnly, origin, p -> true);
        assertEquals(2, allInReach.left());
        assertEquals(0, allInReach.beyond());
        assertNull(allInReach.nearestBeyond());

        BlockPos tieFirst = new BlockPos(10, 64, 0);
        BlockPos tieSecond = new BlockPos(-10, 64, 0);
        BlockPos farther = new BlockPos(20, 64, 0);
        DigCompanionTask.ReachSummary allBeyond = DigCompanionTask.summarize(
                List.of(farther, tieFirst, tieSecond), origin, p -> false);
        assertEquals(3, allBeyond.left());
        assertEquals(3, allBeyond.beyond());
        assertEquals(tieFirst, allBeyond.nearestBeyond());

        BlockPos extremeOrigin = new BlockPos(-30_000_000, -64, -30_000_000);
        BlockPos closerExtreme = new BlockPos(29_999_990, 319, 29_999_990);
        BlockPos fartherExtreme = new BlockPos(30_000_000, 319, 30_000_000);
        double dCloser = DigCompanionTask.distSqr(
                closerExtreme.getX(), closerExtreme.getY(), closerExtreme.getZ(),
                extremeOrigin.getX(), extremeOrigin.getY(), extremeOrigin.getZ());
        double dFarther = DigCompanionTask.distSqr(
                fartherExtreme.getX(), fartherExtreme.getY(), fartherExtreme.getZ(),
                extremeOrigin.getX(), extremeOrigin.getY(), extremeOrigin.getZ());
        assertTrue(Double.isFinite(dCloser));
        assertTrue(Double.isFinite(dFarther));
        assertTrue(dCloser < dFarther);
        DigCompanionTask.ReachSummary extremeSummary = DigCompanionTask.summarize(
                List.of(fartherExtreme, closerExtreme), extremeOrigin, p -> false);
        assertEquals(closerExtreme, extremeSummary.nearestBeyond());
    }

    @Test
    void blockActionOpsMergeAndBuildCellsRespectDuplicatePrecedence() {
        BlockPos p1 = new BlockPos(1, 64, 1);
        BlockPos p2 = new BlockPos(2, 64, 2);
        BlockPos p3 = new BlockPos(3, 64, 3);
        BlockPos p4 = new BlockPos(4, 64, 4);

        List<Target> targets = List.of(
                new Target(p1, null),
                new Target(p1, Blocks.STONE),
                new Target(p2, Blocks.OAK_LOG),
                new Target(p2, null),
                new Target(p3, Blocks.DIRT),
                new Target(p3, Blocks.IRON_ORE),
                new Target(p4, null),
                new Target(p4, null));

        Map<BlockPos, BlockState> merged = BlockActionOps.mergeTargets(targets);
        assertEquals(4, merged.size());
        assertEquals(Blocks.STONE.defaultBlockState(), merged.get(p1));
        assertEquals(Blocks.OAK_LOG.defaultBlockState(), merged.get(p2));
        assertEquals(Blocks.IRON_ORE.defaultBlockState(), merged.get(p3));
        assertTrue(merged.containsKey(p4));
        assertNull(merged.get(p4));

        Cells cells = BlockActionOps.buildCells(targets, 123L);
        assertEquals(4, cells.size());
        assertEquals(Blocks.STONE, cells.seenAt(p1).state().getBlock());
        assertEquals(123L, cells.seenAt(p1).tick());
        assertEquals(Blocks.OAK_LOG, cells.seenAt(p2).state().getBlock());
        assertEquals(Blocks.IRON_ORE, cells.seenAt(p3).state().getBlock());
        assertNull(cells.seenAt(p4));

        Cells plainOnly = BlockActionOps.buildCells(List.of(new Target(p4, null)), 10L);
        assertEquals(1, plainOnly.size());
        assertNull(plainOnly.seenAt(p4));

        Cells namedOnly = BlockActionOps.buildCells(List.of(new Target(p1, Blocks.COAL_ORE)), 20L);
        assertEquals(1, namedOnly.size());
        assertEquals(Blocks.COAL_ORE, namedOnly.seenAt(p1).state().getBlock());
    }

    @Test
    void chunkCacheReusesLookupAndDistinguishesUnloadedFromAir() {
        Map<ChunkPos, Map<BlockPos, BlockState>> loaded = new HashMap<>();
        BlockPos stonePos = new BlockPos(5, 64, 5);
        BlockPos airPos = new BlockPos(6, 64, 6);
        BlockPos negPos = new BlockPos(-1, 64, -1);
        loaded.put(new ChunkPos(0, 0), Map.of(stonePos, Blocks.STONE.defaultBlockState()));
        loaded.put(new ChunkPos(-1, -1), Map.of(negPos, Blocks.IRON_ORE.defaultBlockState()));

        AtomicInteger lookups = new AtomicInteger();
        DigCompanionTask.ChunkCache<Map<BlockPos, BlockState>> cache = new DigCompanionTask.ChunkCache<>(
                (cx, cz) -> {
                    lookups.incrementAndGet();
                    return loaded.get(new ChunkPos(cx, cz));
                },
                (chunk, pos) -> chunk.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState()));

        assertEquals(Blocks.STONE.defaultBlockState(), cache.stateIfLoaded(stonePos.getX(), stonePos.getY(), stonePos.getZ()));
        assertEquals(Blocks.AIR.defaultBlockState(), cache.stateIfLoaded(airPos.getX(), airPos.getY(), airPos.getZ()));
        assertEquals(1, lookups.get());

        assertEquals(Blocks.IRON_ORE.defaultBlockState(), cache.stateIfLoaded(negPos.getX(), negPos.getY(), negPos.getZ()));
        assertEquals(Blocks.AIR.defaultBlockState(), cache.stateIfLoaded(-16, 64, -16));
        assertEquals(2, lookups.get());

        assertEquals(Blocks.STONE.defaultBlockState(), cache.stateIfLoaded(stonePos.getX(), stonePos.getY(), stonePos.getZ()));
        assertEquals(2, lookups.get());

        assertNull(cache.stateIfLoaded(32, 64, 0));
        assertNull(cache.stateIfLoaded(47, 70, 15));
        assertEquals(3, lookups.get());
    }

    private static final class FakeWorld implements WorldView {
        private final Map<BlockPos, BlockState> blocks = new HashMap<>();
        private final WorldBorder border = new WorldBorder();

        void set(BlockPos pos, BlockState state) {
            blocks.put(pos.immutable(), state);
        }

        @Override public WorldBorder border() { return border; }
        @Override public boolean ultraWarm() { return false; }
        @Override public boolean airSection(int x, int y, int z) { return false; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public int getHeight() { return 384; }
        @Override public int getMinBuildHeight() { return -64; }
    }

    @Test
    void equalCostDigsRetainTheEyeFeetThenSphereOrderWithoutSorting() {
        BlockPos feet = new BlockPos(-16, 70, 0);
        BlockPos eye = feet.above();
        assertTrue(DigCompanionTask.nearer(eye, feet, eye, feet));
        assertTrue(DigCompanionTask.nearer(feet, eye.above(), eye, feet));
        assertTrue(DigCompanionTask.nearer(eye.west(), eye.east(), eye, feet));
        assertTrue(DigCompanionTask.nearer(eye.north(), eye.south(), eye, feet));
        assertFalse(DigCompanionTask.nearer(eye.south(), eye.north(), eye, feet));
        assertFalse(DigCompanionTask.nearer(eye, eye, eye, feet));
    }
}
