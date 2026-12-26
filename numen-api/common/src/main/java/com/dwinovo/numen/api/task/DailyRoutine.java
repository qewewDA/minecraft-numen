package com.dwinovo.numen.api.task;

import com.dwinovo.numen.api.entity.NumenPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;

import java.util.List;
import java.util.Set;

/** 条件只由主人日程的开头给出。游戏刻控制间隔，天色与天气只在到点时取样。 */
record DailyRoutine(String time, String weather, String role) {
    static final Set<String> ROLES = Set.of("miner", "builder", "farmer", "porter", "crafter", "guard");

    static boolean marked(String words) {
        return words.startsWith("[idle:");
    }

    /** 非条件日程或无效标记返回空。载入了无法识别的条件时也不能按无条件日程派发。 */
    static DailyRoutine parse(String words) {
        if (!marked(words)) return null;
        int stop = words.indexOf("] ");
        if (stop <= 6 || stop > 40 || words.substring(stop + 2).isBlank()) return null;
        String time = "", weather = "", role = "";
        for (String token : words.substring(6, stop).split(",", -1)) {
            switch (token) {
                case "day", "night" -> {
                    if (!time.isEmpty()) return null;
                    time = token;
                }
                case "clear", "rain" -> {
                    if (!weather.isEmpty()) return null;
                    weather = token;
                }
                default -> {
                    if (!role.isEmpty() || !ROLES.contains(token)) return null;
                    role = token;
                }
            }
        }
        return new DailyRoutine(time, weather, role);
    }

    record Scene(boolean cycle, long dayTime, boolean rain, boolean unsafe) {
        boolean day() {
            return Math.floorMod(dayTime, Schedule.DAY_TICKS) < Schedule.DAY_TICKS / 2;
        }
    }

    boolean matches(Scene scene) {
        if (scene == null || scene.unsafe()) return false;
        if (!scene.cycle() && (!time.isEmpty() || !weather.isEmpty())) return false;
        return (time.isEmpty() || scene.day() == time.equals("day"))
                && (weather.isEmpty() || scene.rain() == weather.equals("rain"));
    }

    /** 查询只看已加载的实体。不会为日程读区块或启动寻路。 */
    static Scene observe(NumenPlayer body) {
        var level = body.level();
        var type = level.dimensionType();
        boolean unsafe = body.hurtTime > 0 || body.isOnFire() || body.isInLava() || body.getTicksFrozen() > 0
                || body.getAirSupply() < body.getMaxAirSupply() / 2
                || !level.getEntitiesOfClass(Mob.class, body.getBoundingBox().inflate(8),
                    mob -> mob instanceof Enemy && mob.isAlive() && body.distanceToSqr(mob) <= 64).isEmpty();
        return new Scene(type.hasSkyLight() && !type.hasFixedTime(), level.getDayTime(), level.isRaining(), unsafe);
    }

    static List<String> roles(List<Schedule> schedules, Scene scene, boolean availableOnly) {
        return schedules.stream().map(s -> parse(s.words())).filter(r -> r != null && !r.role.isEmpty())
                .filter(r -> !availableOnly || r.matches(scene)).map(DailyRoutine::role).distinct().sorted().toList();
    }
}
