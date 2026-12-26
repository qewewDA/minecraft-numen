package com.dwinovo.numen.api.agent.loop;

import com.dwinovo.numen.api.agent.provider.Usage;
import com.dwinovo.numen.api.ai.AiLog;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 单同伴的本地用量线。使用服务商已报告的新处理量，缓存读不计，无法预知正在生成的那一轮的花费。
 * 只保存日期与数字。上一轮达到限额就不再发请求；未启用的限额为零。
 */
public final class ModelPolicy {

    private static final Set<String> FIELDS = Set.of("dailyTokens", "runTokens", "goalTokens", "routineProfile",
            "preflight", "reserveOutputTokens");
    /** 面板只读数据。档案只给本地条目名，不包含地址或凭据。 */
    public record Snapshot(long dailyTokens, long dailyUsed, long runTokens, long runUsed,
                           long goalTokens, long goalUsed, long nextResetEpochMillis, long estimatedInputTokens,
                           long reserveOutputTokens, String routineProfile, String primaryProfile,
                           String lastProfile, boolean preflight, boolean invalid) {}

    private final boolean preflight;
    private final long reserveOutputTokens;
    private long estimatedInputTokens;
    private final long dailyLimit;
    private final long runLimit;
    private final long goalLimit;
    private final String routineProfile;
    private final Supplier<LocalDate> clock;
    private final Consumer<JsonObject> persist;
    private LocalDate day;
    private long spentToday;
    private boolean invalid;

    public ModelPolicy(JsonObject config, Supplier<JsonObject> saved, Supplier<LocalDate> clock,
                       Consumer<JsonObject> persist) {
        if (!FIELDS.containsAll(config.keySet())) throw new IllegalArgumentException("unrecognized model policy setting");
        this.clock = clock;
        this.persist = persist;
        if (config.has("preflight") && (!(config.get("preflight") instanceof JsonPrimitive flag) || !flag.isBoolean())) {
            throw new IllegalArgumentException("expected a boolean preflight flag");
        }
        this.preflight = config.has("preflight") && config.get("preflight").getAsBoolean();
        this.reserveOutputTokens = cap(config, "reserveOutputTokens");
        this.dailyLimit = cap(config, "dailyTokens");
        this.runLimit = cap(config, "runTokens");
        this.goalLimit = cap(config, "goalTokens");
        if (config.has("routineProfile") && (!(config.get("routineProfile") instanceof JsonPrimitive p) || !p.isString())) {
            throw new IllegalArgumentException("expected a profile id");
        }
        this.routineProfile = config.has("routineProfile") ? config.get("routineProfile").getAsString().strip() : "";
        this.day = clock.get();
        if (dailyLimit > 0) {
            JsonObject state = saved.get();
            if (state != null) {
                if (!state.has("spent") || !state.has("day")) throw new IllegalArgumentException("missing usage");
                if (!(state.get("day") instanceof JsonPrimitive dateText) || !dateText.isString()) {
                    throw new IllegalArgumentException("invalid usage day");
                }
                LocalDate date = LocalDate.parse(dateText.getAsString());
                if (date.getYear() < 1 || date.getYear() > 9999) throw new IllegalArgumentException("invalid usage day");
                long tokens = cap(state, "spent");
                if (!date.isBefore(day)) {
                    day = date;
                    spentToday = tokens;
                }
            }
        }
    }

    public static ModelPolicy invalid() {
        ModelPolicy noRequests = new ModelPolicy(new JsonObject(), () -> null, LocalDate::now, ignored -> {});
        noRequests.invalid = true;
        return noRequests;
    }

    private static long cap(JsonObject obj, String key) {
        if (!obj.has(key)) return 0;
        if (obj.get(key) instanceof JsonPrimitive p && p.isNumber()) {
            long value = p.getAsBigDecimal().longValueExact();
            if (value >= 0) return value;
        }
        throw new IllegalArgumentException("invalid token count");
    }

    public String routineProfile() {
        return routineProfile;
    }

    /** goalTokens 由现有长期目标台账提供。没有活动目标时传零。 */
    public Cause check(long runTokens, long goalTokens) {
        if (invalid) return Cause.of(Cause.POLICY_ERROR);
        if (dailyLimit > 0) {
            rollDay();
            if (spentToday >= dailyLimit) return Cause.of(Cause.DAILY_LIMIT);
        }
        if (goalLimit > 0 && goalTokens >= goalLimit) return Cause.of(Cause.GOAL_LIMIT);
        if (runLimit > 0 && runTokens >= runLimit) return Cause.of(Cause.RUN_LIMIT);
        return null;
    }

    /** 预估未扣缓存。只有明确开启预检时，才用输入估值与输出预留阻止调用。负数表示没有活动目标。 */
    public Cause preflight(long runUsed, long activeGoalUsed, long inputTokens) {
        estimatedInputTokens = Math.max(0, inputTokens);
        Cause limit = check(runUsed, activeGoalUsed);
        if (limit != null || !preflight) return limit;
        if (exceeds(dailyLimit, spentToday) || exceeds(runLimit, runUsed)
                || (activeGoalUsed >= 0 && exceeds(goalLimit, activeGoalUsed))) {
            return Cause.of(Cause.ESTIMATED_LIMIT);
        }
        return null;
    }

    private boolean exceeds(long limit, long used) {
        if (limit == 0) return false;
        long remaining = limit - Math.max(0, used);
        return estimatedInputTokens > remaining || reserveOutputTokens > remaining - estimatedInputTokens;
    }

    public Snapshot snapshot(long runUsed, long goalUsed, String primaryProfile, String lastProfile) {
        rollDay();
        long reset = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return new Snapshot(dailyLimit, spentToday, runLimit, runUsed, goalLimit, goalUsed, reset,
                estimatedInputTokens, reserveOutputTokens, routineProfile, primaryProfile, lastProfile, preflight, invalid);
    }

    private void rollDay() {
        LocalDate today = clock.get();
        if (today.isAfter(day)) {
            day = today;
            spentToday = 0;
        }
    }

    public void on(LoopEvent event) {
        if (invalid || !(event instanceof LoopEvent.ModelUsed used) || used.usage() == null) return;
        rollDay();
        long previous = spentToday;
        spentToday = addFresh(spentToday, used.usage());
        if (dailyLimit == 0 || spentToday == previous) return;
        long warning = dailyLimit - dailyLimit / 5;
        if (previous < warning && spentToday >= warning) {
            AiLog.LOG.warn("[numen-budget] daily usage reached {} of {} fresh tokens", spentToday, dailyLimit);
        }
        JsonObject next = new JsonObject();
        next.addProperty("day", day.toString());
        next.addProperty("spent", spentToday);
        try {
            persist.accept(next);
        } catch (RuntimeException error) {
            invalid = true;
            AiLog.LOG.warn("[numen-budget] cannot schedule the local usage write. Blocking new requests");
        }
    }

    /** 服务商计数异常时不让负值或溢出抵消之前已发生的消耗。 */
    public static long addFresh(long old, Usage usage) {
        if (usage == null) return old;
        return add(add(add(old, usage.input()), usage.cacheWrite()), usage.output());
    }

    private static long add(long a, long b) {
        if (b <= 0) return a;
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
