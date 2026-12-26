package com.dwinovo.numen.api.client.screen.chat;

import com.dwinovo.numen.api.agent.goal.GoalState;
import com.dwinovo.numen.api.agent.tool.TodoTool;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.mind.CompanionState;
import com.dwinovo.numen.api.mind.Feed;
import net.minecraft.client.resources.language.NumenTestLanguage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class JobPanelTest {
    @BeforeAll
    static void english() {
        NumenTestLanguage.install();
    }

    @Test
    void budgetShowsDistinctScopesProfilesAndEstimateWithoutOverflow() {
        String budget = JobPanel.budgetText(new com.dwinovo.numen.api.agent.loop.ModelPolicy.Snapshot(
                Long.MAX_VALUE, 300, 0, 45, 600, 450, 0, 199, 20, "rout", "main", "last-used", true, false));
        for (String value : List.of("300", Long.toString(Long.MAX_VALUE), "45", "600", "450", "rout",
                "main", "last-used", "199", "20")) assertTrue(budget.contains(value), budget);
    }

    @Test
    void thePlanBelongsToThisCompanionAndThisGoalOnly() {
        UUID her = UUID.randomUUID();
        var view = new CompanionView(her, null, ignored -> { });
        var goal = GoalState.of("盖一座桥", 1234);
        goal.setLastReason("需要圆石");
        var state = CompanionState.idle().toJson();
        state.add("goal", goal.toJson());
        view.apply(List.of(new Feed.Status(CompanionState.fromJson(state))));
        var panel = JobPanel.group(view, "取材料", (who, since) -> {
            assertEquals(her, who);
            assertEquals(1234L, since.longValue());
            return List.of(new TodoTool.Item("去箱子取圆石", TodoTool.Status.IN_PROGRESS));
        });
        assertTrue(panel.note().contains("盖一座桥"));
        assertTrue(panel.note().contains("需要圆石"));
        assertEquals(3, panel.items().size());
        assertNull(panel.items().get(0).id());
        view.apply(List.of(new Feed.Status(CompanionState.idle())));
        var empty = JobPanel.group(view, null, (who, since) -> fail("no active goal"));
        assertFalse(empty.note().contains("盖一座桥"));
        assertTrue(empty.items().isEmpty());
    }

    @Test
    void aGoalWithoutAStartTimeNeverInheritsAnOldPlan() {
        var view = new CompanionView(UUID.randomUUID(), null, ignored -> { });
        var state = CompanionState.idle().toJson();
        state.add("goal", GoalState.of("整理箱子", 0).toJson());
        view.apply(List.of(new Feed.Status(CompanionState.fromJson(state))));
        var group = JobPanel.group(view, null, (who, since) -> fail("no known start"));
        assertEquals(1, group.items().size());
    }
}
