package com.dwinovo.numen.api.client.command;

import net.minecraft.client.resources.language.I18n;
import com.dwinovo.numen.api.data.ModLanguageData.Keys;
import com.dwinovo.numen.api.agent.goal.GoalPrompts;
import com.dwinovo.numen.api.agent.goal.GoalState;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.client.agent.ClientCompanions;
import com.dwinovo.numen.api.client.agent.NumenRoster;
import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

/**
 * {@code /goal} —— 一个跨轮次活着的长期目标。
 *
 * <p>除 {@code pause}、{@code resume}、{@code clear} 等完整控制词外，<b>认不出的一律当目标
 * 正文</b>——这跟别的斜杠命令相反(那些认不出就报错),因为这条命令的主要用法就是直接说
 * 要干什么:{@code /goal 把家门口那片林子清干净}。
 */
final class GoalCommand implements ChatCommand {

    @Override
    public String name() {
        return "goal";
    }

    @Override
    public String description() {
        return I18n.get(Keys.CMD_GOAL);
    }

    @Override
    public String argHint() {
        return I18n.get(Keys.CMD_GOAL_ARGS);
    }

    @Override
    public boolean touchesContext() {
        return true;
    }

    /** {@code clear} 的说法。主人想收工时脑子里冒出哪个词都算,不该让他猜对才行。 */
    private static final java.util.Set<String> CLEAR_WORDS =
            java.util.Set.of("clear", "stop", "off", "reset", "none", "cancel");

    @Override
    public String run(CompanionView loop, String args) {
        if (loop == null) return I18n.get("numen.jobs.unavailable");
        GoalState goal = loop.goal();
        if (args.isBlank()) {
            return status(goal);
        }
        if ("pause".equalsIgnoreCase(args) || "暂停".equals(args)) {
            return I18n.get(loop.pauseGoal() ? "numen.jobs.paused" : "numen.jobs.cannot_pause");
        }
        if ("resume".equalsIgnoreCase(args) || "继续".equals(args)) {
            return I18n.get(loop.resumeGoal() ? "numen.jobs.resumed" : "numen.jobs.cannot_resume");
        }
        if (!loop.hasBrain()) return I18n.get("numen.jobs.unavailable");
        if (CLEAR_WORDS.contains(args.toLowerCase(Locale.ROOT))) {
            if (goal == null) {
                return I18n.get(Keys.CMD_GOAL_NONE_TO_CLEAR);
            }
            loop.clearGoal(null);
            return I18n.get(Keys.CMD_GOAL_CLEARED, goal.objective());
        }
        String shared = assignedTask(args);
        GoalState next = GoalState.of(shared == null ? args : shared, System.currentTimeMillis());
        var client = Minecraft.getInstance();
        if (shared == null && client != null && client.isSingleplayer()) {
            String owner = duplicateOwner(loop.entityUuid(), next.objective(), NumenRoster.instance().entries(),
                    id -> ClientCompanions.get(id).map(CompanionView::goal).orElse(null));
            if (owner != null) return I18n.get("numen.jobs.duplicate", owner);
        }
        // 换掉一个还在跑的目标不静默:旧的那句原样说出来,想找回自己再贴一遍。
        String replaced = goal == null ? null : I18n.get(Keys.CMD_GOAL_REPLACED, goal.objective());
        loop.setGoal(next, ChatCommands.PREFIX + name() + " " + args);
        // 目标本身不再复述一遍:聊天里已有主人的气泡，资料页也能看到。
        return replaced;
    }

    /** 明确指派同一任务给当前同伴时，去掉控制词。只认带正文的完整单词。 */
    static String assignedTask(String args) {
        int n = "assign".length();
        if (!args.regionMatches(true, 0, "assign", 0, n) || args.length() <= n
                || !Character.isWhitespace(args.charAt(n))) return null;
        String task = args.substring(n).strip();
        return task.isEmpty() ? null : task;
    }

    /** 只认其他同伴正在执行、正文完全相同的目标，避免误合并名称、坐标或数量不同的任务。 */
    static String duplicateOwner(UUID current, String task, List<NumenRoster.Entry> roster,
                                 Function<UUID, GoalState> goals) {
        for (var entry : roster) {
            if (current.equals(entry.uuid())) continue;
            GoalState other = goals.apply(entry.uuid());
            if (other != null && !other.paused() && task.equals(other.objective())) return entry.name();
        }
        return null;
    }

    /** 无参时看的东西:条件、跑了多久、判了几轮、烧了多少、<b>评估器最近说还差什么</b>。 */
    private static String status(GoalState goal) {
        if (goal == null) {
            return I18n.get(Keys.CMD_GOAL_EMPTY);
        }
        String status = I18n.get(Keys.CMD_GOAL_STATUS, goal.objective(),
                GoalPrompts.elapsed(goal.elapsedMs(System.currentTimeMillis())), goal.turnsExecuted(),
                goal.tokensUsed());
        if (goal.paused()) status = I18n.get("numen.jobs.paused") + "\n" + status;
        return goal.lastReason() == null ? status
                : status + "\n" + I18n.get(Keys.CMD_GOAL_MISSING, goal.lastReason());
    }
}
