package com.dwinovo.numen.api.client.screen.settings;

import com.dwinovo.numen.api.agent.llm.NumenLlmClient;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.client.ClientMachines;
import com.dwinovo.numen.api.client.agent.ClientCompanions;
import com.dwinovo.numen.api.client.ui.frame.Frame;
import com.dwinovo.numen.api.client.ui.part.PageKit;
import com.dwinovo.numen.api.client.ui.part.Scroller;
import com.dwinovo.numen.api.data.ModLanguageData.Keys;
import com.dwinovo.numen.api.mind.ClientMachine;
import com.dwinovo.numen.api.mind.LibraryDesk;
import com.dwinovo.numen.api.mind.ProfileRouteCheck;
import com.dwinovo.numen.api.mind.Token3ProfileReview.ApplyStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;

import java.util.concurrent.CompletableFuture;

/** 只在模型列表里按玩家选择核对一份旧档。磁盘操作与其他本机设置共用串行队列。 */
final class ProfileReviewPage extends SettingsPage {
    private final ClientMachine machine = ClientMachines.get();
    private final Scroller scroll = new Scroller();
    private final String name;
    private final String id;
    private ProfileRouteCheck check;
    private String message = Keys.ROUTE_LOADING;
    private boolean confirming;
    private final long version;

    ProfileReviewPage(Host host, String id, String name) {
        super(host);
        this.name = name;
        this.id = id;
        version = machine.library(ProviderLibrary.KIND).version();
        CompletableFuture.supplyAsync(() -> ProfileRouteCheck.inspect(machine.root(), machine.models(), id),
                machine.home().io().executor()).whenCompleteAsync((preview, error) -> {
            if (error != null) {
                message = Keys.ROUTE_ERROR;
                return;
            }
            check = preview;
            message = switch (preview.status()) {
                case MATCH -> Keys.ROUTE_MATCH;
                case NO_ENTRY -> Keys.ROUTE_NONE;
                case MANUAL -> Keys.ROUTE_MANUAL;
                case CHECK_KEY -> Keys.ROUTE_KEY;
                case READY -> Keys.ROUTE_READY;
            };
        }, Minecraft.getInstance());
    }

    @Override protected void build() {}

    @Override
    protected void draw(Frame f) {
        PageKit.phead(f, x, y, w, I18n.get(Keys.PROVIDER_TITLE), I18n.get(Keys.ROUTE_REVIEW), host::pop);
        int left = bodyX(), width = Math.max(1, bodyW());
        int cy = scroll.begin(f, x, y + PageKit.HEAD_H, w, h - PageKit.HEAD_H) + 8;
        cy += PageKit.paragraph(f, left, cy, width, name, f.pal().text()) + 4;
        if (check != null && check.status() != ProfileRouteCheck.Status.NO_ENTRY) {
            cy = route(f, cy, Keys.ROUTE_CURRENT, check.current());
            cy = route(f, cy, Keys.ROUTE_EXPECTED, check.expected());
        }
        cy += PageKit.paragraph(f, left, cy, width, I18n.get(message), f.pal().text2()) + 9;
        if (Keys.ROUTE_READY.equals(message)) {
            if (!confirming) {
                PageKit.button(f, "route:review", left, cy, width, 18, null,
                        I18n.get(Keys.ROUTE_RESTORE), () -> confirming = true);
            } else {
                cy += PageKit.paragraph(f, left, cy, width, I18n.get(Keys.ROUTE_CONFIRM), f.pal().text()) + 6;
                // 同一位置再次点击只能取消，不能因双击直接写入。
                PageKit.button(f, "route:cancel", left, cy, width, 18, null,
                        I18n.get(Keys.ROUTE_CANCEL), () -> confirming = false);
                cy += 23;
                PageKit.primary(f, "route:apply", left, cy, width, 18, I18n.get(Keys.ROUTE_APPLY), true, this::apply);
            }
            cy += 23;
        }
        scroll.end(f, cy + 10);
    }

    private int route(Frame f, int cy, String title, String value) {
        cy += PageKit.groupTitle(f, bodyX(), cy, I18n.get(title));
        return cy + PageKit.paragraph(f, bodyX(), cy, Math.max(1, bodyW()),
                value.isEmpty() ? I18n.get(Keys.ROUTE_HIDDEN) : value, f.pal().text()) + 8;
    }

    private void apply() {
        if (!confirming || check == null || !Keys.ROUTE_READY.equals(message)) return;
        confirming = false;
        message = Keys.ROUTE_LOADING;
        var library = machine.library(ProviderLibrary.KIND);
        CompletableFuture.supplyAsync(() -> {
            // 只有当前预览仍有效才允许写入。锁住内存表，避免重载覆盖正在排队的新编辑。
            synchronized (library.shelf()) {
                synchronized (machine.keychain()) {
                    if (version != library.version()) return ApplyStatus.STALE_PLAN;
                    ApplyStatus result = check.confirm(machine.root(), machine.models());
                    if (result == ApplyStatus.APPLIED) {
                        machine.keychain().reload();
                        library.reload();
                        NumenLlmClient.reset();
                    }
                    return result;
                }
            }
        }, machine.home().io().executor()).whenCompleteAsync((status, error) -> {
            if (error != null) {
                message = Keys.ROUTE_ERROR;
            } else if (status == ApplyStatus.APPLIED) {
                message = Keys.ROUTE_DONE;
                check = null;
                ClientCompanions.library().ask(LibraryDesk.PROVIDER);
            } else {
                message = status == ApplyStatus.STALE_PLAN ? Keys.ROUTE_STALE : Keys.ROUTE_ERROR;
            }
        }, Minecraft.getInstance());
    }
}
