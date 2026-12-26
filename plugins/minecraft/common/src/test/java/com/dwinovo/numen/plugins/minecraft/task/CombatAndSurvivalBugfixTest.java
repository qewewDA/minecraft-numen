package com.dwinovo.numen.plugins.minecraft.task;

import com.dwinovo.numen.plugins.minecraft.task.chain.MLGChain;
import com.dwinovo.numen.plugins.minecraft.task.combat.AttackCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.combat.Fleeing;
import com.dwinovo.numen.plugins.minecraft.task.interact.InteractAtCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.locate.LocateBiomeCompanionTask;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 战斗、生存链、交互与定位任务的回归单测。 */
@Tag("mc")
class CombatAndSurvivalBugfixTest {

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

    /** AttackCompanionTask.dealingWith 面对空实体不能抛出 NPE。 */
    @Test
    void attackDealingWithNullAttackerReturnsFalse() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        AttackCompanionTask task = new AttackCompanionTask(null, null);
        assertFalse(task.dealingWith(null, null));
    }

    /** 携带两桶及以上水时,倒出一桶后只要水桶数未恢复且手上有空桶,仍应继续收水。 */
    @Test
    void mlgNeedsReclaimSupportsMultipleWaterBuckets() {
        assertTrue(MLGChain.needsReclaim(1, 0, 1), "单桶水倒出后应收回");
        assertFalse(MLGChain.needsReclaim(0, 1, 1), "单桶水已收回");
        assertTrue(MLGChain.needsReclaim(1, 1, 2), "双桶水倒出一桶后仍应继续收");
        assertFalse(MLGChain.needsReclaim(0, 2, 2), "双桶水已全部收回");
        assertTrue(MLGChain.needsReclaim(2, 1, 2), "原本已有空桶时,未收完前仍应收");
        assertFalse(MLGChain.needsReclaim(1, 2, 2), "原本已有空桶时,水桶数恢复后立刻停止");
        assertFalse(MLGChain.needsReclaim(1, 1, 1), "倒水失败未消耗水桶时不应进入收水");
        assertFalse(MLGChain.needsReclaim(0, 0, 1), "没有空桶时不能收水");
    }

    /** 空中右键必须同时检查主手和副手是否持有身体约束物品(食物、末影珍珠)。 */
    @Test
    void interactAtAirCheckInspectsBothHands() {
        assumeTrue(booted, "Minecraft bootstrap unavailable");
        assertNotNull(InteractAtCompanionTask.airBodyBoundReason(Items.BREAD, Items.AIR));
        assertNotNull(InteractAtCompanionTask.airBodyBoundReason(Items.AIR, Items.BREAD));
        assertNotNull(InteractAtCompanionTask.airBodyBoundReason(Items.STICK, Items.ENDER_PEARL));
        assertNull(InteractAtCompanionTask.airBodyBoundReason(Items.AIR, Items.AIR));
        assertNull(InteractAtCompanionTask.airBodyBoundReason(Items.STICK, Items.SHIELD));
    }

    /** 生物群系定位在虚空或高于建造上限时应先夹紧 Y,不能抛出 IllegalArgumentException。 */
    @Test
    void locateBiomeProbeHeightsClampOutOfRangeY() {
        int[] voidProbe = LocateBiomeCompanionTask.probeHeights(-128, -64, 320);
        assertTrue(voidProbe.length > 0);
        assertEquals(-63, voidProbe[0]);

        int[] skyProbe = LocateBiomeCompanionTask.probeHeights(500, -64, 320);
        assertTrue(skyProbe.length > 0);
        assertEquals(320, skyProbe[0]);

        int[] normalProbe = LocateBiomeCompanionTask.probeHeights(64, -64, 320);
        assertTrue(normalProbe.length > 0);
        assertEquals(64, normalProbe[0]);
    }

    /** 逃跑重规划遇到游戏时间回退(切维度)时应立即触发重算,不能卡住。 */
    @Test
    void fleeingShouldReplanWhenClockMovesBackward() {
        assertFalse(Fleeing.shouldReplan(100L, 100L));
        assertFalse(Fleeing.shouldReplan(119L, 100L));
        assertTrue(Fleeing.shouldReplan(120L, 100L));
        assertTrue(Fleeing.shouldReplan(5L, 100L), "切维度导致游戏时间变小时必须重规划");
    }
}
