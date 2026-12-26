package com.dwinovo.numen.api.client.agent;

import com.dwinovo.numen.api.client.data.ClientPrefs;
import com.dwinovo.numen.api.client.hud.NumenHudToasts;
import com.dwinovo.numen.api.client.ui.NumenToasts;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.world.entity.monster.Monster;

/** 单机本地提醒。只看身边已加载的同伴和可见生物，不调用模型，也不改变玩家的物品或行动。 */
final class CareAlerts {
    private int ticks;
    private int quiet;
    private String previous;
    private int discoveryCooldown;
    private net.minecraft.core.GlobalPos discovery;

    void tick() {
        var mc = Minecraft.getInstance();
        if (!mc.isSingleplayer() || !ClientPrefs.careAlerts()) {
            reset();
            return;
        }
        if (mc.isPaused()) return;
        if (++ticks % 20 != 0) return;
        var me = mc.player;
        if (me == null || mc.level == null || !me.isAlive() || me.isCreative() || me.isSpectator()) {
            reset();
            return;
        }
        String companion = null;
        net.minecraft.world.entity.player.Player partner = null;
        for (var entry : NumenRoster.instance().entries()) {
            var body = mc.level.getPlayerByUUID(entry.uuid());
            if (body != null && body.isAlive() && body.distanceToSqr(me) <= 16 * 16) {
                if (partner == null || body.getHealth() / body.getMaxHealth() < partner.getHealth() / partner.getMaxHealth()) {
                    partner = body;
                    companion = entry.name();
                }
            }
        }
        if (partner == null) {
            reset();
            return;
        }
        boolean danger = !mc.level.getEntitiesOfClass(Monster.class, me.getBoundingBox().inflate(6),
                mob -> mob.isAlive() && mob.distanceToSqr(me) <= 36 && me.hasLineOfSight(mob)).isEmpty();
        if (discoveryCooldown > 0) discoveryCooldown--;
        boolean hurt = partner.getHealth() <= 0.35f * partner.getMaxHealth();
        String message = next(me.getHealth(), me.getMaxHealth(), me.getFoodData().getFoodLevel(), danger, hurt);
        if (message != null) NumenHudToasts.push(NumenToasts.Severity.WARN, I18n.get(message, companion));
        if (previous != null || quiet > 0 || discoveryCooldown > 0 || !me.hasLineOfSight(partner)) return;
        // 只看同伴当前视线落到的第一个方块，不能透视岩壁或搜未加载区块。
        var hit = partner.pick(4.5, 1.0f, false);
        if (hit instanceof net.minecraft.world.phys.BlockHitResult block
                && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
            var pos = block.getBlockPos();
            var found = net.minecraft.core.GlobalPos.of(mc.level.dimension(), pos);
            if (found.equals(discovery) || !mc.level.hasChunkAt(pos)) return;
            var state = mc.level.getBlockState(pos);
            if (state.is(net.minecraft.tags.BlockTags.DIAMOND_ORES) || state.is(net.minecraft.tags.BlockTags.EMERALD_ORES)) {
                discovery = found;
                discoveryCooldown = 120;
                NumenHudToasts.push(NumenToasts.Severity.INFO, I18n.get("numen.care.ore", companion,
                        state.getBlock().getName().getString(), pos.getX(), pos.getY(), pos.getZ()));
            }
        }
    }

    /** 每秒采样一次，持续危险只提醒一次。新出现的低血量可以越过普通冷却。 */
    String next(float hp, float max, int food, boolean danger) {
        return next(hp, max, food, danger, false);
    }

    String next(float hp, float max, int food, boolean danger, boolean hurt) {
        if (quiet > 0) quiet--;
        String kind = hp > 0 && hp <= max * 0.35f ? "numen.care.health"
                : hurt ? "numen.care.partner"
                : danger ? "numen.care.danger" : food <= 6 ? "numen.care.hunger" : null;
        if (kind == null) {
            previous = null;
            return null;
        }
        boolean urgent = "numen.care.health".equals(kind) ||
                (hurt && !"numen.care.health".equals(previous));
        if (kind.equals(previous) || quiet > 0 && !urgent) return null;
        previous = kind;
        quiet = 45;
        return kind;
    }

    void reset() {
        ticks = quiet = discoveryCooldown = 0;
        discovery = null;
        previous = null;
    }
}
