package com.dwinovo.numen.api.client.screen.chat;

import com.dwinovo.numen.api.agent.goal.GoalState;
import com.dwinovo.numen.api.agent.loop.Hold;
import com.dwinovo.numen.api.agent.tool.TodoTool;
import com.dwinovo.numen.api.client.agent.CauseWords;
import com.dwinovo.numen.api.client.agent.ClientCompanions;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.client.command.ChatCommands;
import com.dwinovo.numen.api.client.ui.part.ProfilePane;
import com.dwinovo.numen.api.client.ui.part.ProfilePane.Item;
import com.dwinovo.numen.api.client.ui.part.ProfilePane.Tone;
import net.minecraft.client.resources.language.I18n;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** 只读循环快照与本次目标期间的清单。暂停、继续与斜杠命令共用入口。 */
final class JobPanel {
    private static final String PAUSE = "jobs-pause", RESUME = "jobs-resume";

    private JobPanel() {}

    static ProfilePane.Group group(CompanionView view, String activity,
                                   BiFunction<UUID, Long, List<TodoTool.Item>> latest) {
        var status = view.status();
        GoalState goal = view.goal();
        List<Item> items = new ArrayList<>();
        List<String> detail = new ArrayList<>();
        if (goal != null) {
            boolean paused = goal.paused();
            String control = !view.hasBrain() || status.hold() == Hold.EXTERNAL ? null : paused ? RESUME : PAUSE;
            String label = control == null ? "unavailable" : paused ? "resume" : "pause";
            items.add(Item.icon(control, paused ? "play" : "pause", I18n.get("numen.jobs." + label),
                    I18n.get("numen.jobs.usage", goal.turnsExecuted(), goal.tokensUsed()),
                    control == null ? Tone.FAINT : Tone.NORMAL));
            if (paused) detail.add(I18n.get("numen.jobs.paused"));
            detail.add(goal.objective());
            if (goal.lastReason() != null) detail.add(I18n.get("numen.jobs.remaining", goal.lastReason()));
            var plan = goal.startedAt() > 0 ? latest.apply(view.entityUuid(), goal.startedAt()) : List.<TodoTool.Item>of();
            if (!plan.isEmpty()) {
                String step = plan.stream().filter(item -> item.status() == TodoTool.Status.IN_PROGRESS)
                        .map(TodoTool.Item::content).findFirst().orElse(null);
                items.add(Item.icon(null, "check", I18n.get("numen.chat.plan", PlanChecklist.done(plan), plan.size()),
                        step, Tone.NORMAL));
            }
        } else {
            detail.add(I18n.get(view.hasBrain() ? "numen.jobs.empty" : "numen.jobs.unavailable"));
        }
        if (activity != null && !activity.isBlank()) {
            items.add(Item.icon(null, "clock", I18n.get("numen.jobs.activity"), activity, Tone.NORMAL));
        }
        if (status.holdReason() != null) detail.add(CauseWords.text(status.holdReason()));
        var budget = view.modelBudget();
        List<ProfilePane.Marker> markers = List.of();
        if (view.hasBrain() && net.minecraft.client.Minecraft.getInstance() != null
                && net.minecraft.client.Minecraft.getInstance().isSingleplayer()) {
            items.add(Item.icon("jobs-local-refresh", "map-pin", I18n.get("numen.local.refresh"), null, Tone.NORMAL));
            items.add(Item.icon("jobs-local-follow", "person", I18n.get("numen.local.follow"), null, Tone.NORMAL));
            items.add(Item.icon("jobs-local-stop", "stop", I18n.get("numen.local.stop"), null, Tone.DANGER));
            items.add(Item.icon("pal-status","person",I18n.get("numen.pal.title"),null,Tone.NORMAL));
            boolean quick = view.partner().quick();
            items.add(Item.icon(quick?"pal-quick off":"pal-quick on",quick?"pause":"play",
                    I18n.get(quick?"numen.pal.turnOff":"numen.pal.turnOn"),
                    I18n.get("numen.pal.localCount",view.partner().answered()),Tone.NORMAL));
            items.add(Item.icon("pal-diary","clock",I18n.get("numen.pal.journal"),null,Tone.NORMAL));
            items.add(Item.icon("pal-plan","map-pin",I18n.get("numen.pal.advice"),null,Tone.NORMAL));
            if (!view.partner().detail().isBlank()) detail.add(0,view.partner().detail());
            var local = view.localWork();
            var report = local.report();
            if (report != null) {
                markers = report.markers();
                detail.add(report.note(local.page(), System.currentTimeMillis()));
                if (report.pages() > 1) {
                    items.add(Item.icon("jobs-local-page", "right", I18n.get("numen.local.page",
                            local.page() + 1, report.pages()), null, Tone.NORMAL));
                }
            }
            detail.add(I18n.get("numen.local.take"));
        }
        if (budget != null) detail.add(budgetText(budget));
        return new ProfilePane.Group(I18n.get("numen.jobs.title"), items, String.join("\n", detail), markers);
    }

    private static final java.time.format.DateTimeFormatter LOCAL_TIME =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", java.util.Locale.ROOT);

    static String budgetText(com.dwinovo.numen.api.agent.loop.ModelPolicy.Snapshot b) {
        var lines = new ArrayList<String>();
        if (b.invalid()) lines.add(I18n.get("numen.cause.local.policy_error"));
        lines.add(quota(b.dailyTokens() > 0 ? "today" : "session", b.dailyUsed(), b.dailyTokens()));
        lines.add(quota("run", b.runUsed(), b.runTokens()));
        lines.add(quota("goal", b.goalUsed(), b.goalTokens()));
        lines.add(I18n.get("numen.jobs.reset", LOCAL_TIME.format(java.time.Instant.ofEpochMilli(
                b.nextResetEpochMillis()).atZone(java.time.ZoneId.systemDefault()))));
        lines.add(I18n.get("numen.jobs.primary", profile(b.primaryProfile())));
        lines.add(I18n.get("numen.jobs.routine", profile(b.routineProfile())));
        lines.add(I18n.get("numen.jobs.last", profile(b.lastProfile())));
        lines.add(I18n.get(b.preflight() ? "numen.jobs.estimate_on" : "numen.jobs.estimate_off",
                b.estimatedInputTokens(), b.reserveOutputTokens()));
        return String.join("\n", lines);
    }

    private static String quota(String key, long used, long max) {
        return I18n.get("numen.jobs." + key, used, max == 0 ? I18n.get("numen.jobs.unlimited") : Long.toString(max));
    }

    private static String profile(String name) {
        return name == null || name.isBlank() ? "—" : name;
    }

    static boolean click(UUID her, String id, Consumer<String> reply) {
        if (id != null && id.startsWith("pal-")) {
            reply.accept(ChatCommands.dispatch(ClientCompanions.getOrCreate(her), "/pal " + id.substring(4)));
            return true;
        }
        if (id != null && id.startsWith("jobs-local-")) {
            var view = ClientCompanions.getOrCreate(her);
            if ("jobs-local-page".equals(id)) view.localWork().advance();
            else reply.accept(ChatCommands.dispatch(view, "/local " + id.substring("jobs-local-".length())));
            return true;
        }
        if (!PAUSE.equals(id) && !RESUME.equals(id)) return false;
        reply.accept(ChatCommands.dispatch(ClientCompanions.getOrCreate(her),
                PAUSE.equals(id) ? "/goal pause" : "/goal resume"));
        return true;
    }
}
