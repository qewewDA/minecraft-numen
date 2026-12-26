package com.dwinovo.numen.api.client.ui.widget;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static com.dwinovo.numen.api.client.ui.widget.WidgetTestSupport.C;
import static com.dwinovo.numen.api.client.ui.widget.WidgetTestSupport.FakeSurface;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 输入框与宿主的联动纪律:<b>焦点是边沿事件,不是电平</b>。
 *
 * <h2>这条纪律修的是什么</h2>
 * 自绘输入框把编辑交给宿主的真控件之后,"谁有焦点"要靠 {@code TextField} 每帧同步
 * 过去。一开始写成了每帧都调一次 {@code setFocused}——看着无害,实际把输入法废了:
 *
 * <pre>
 *   ContingameIME 在 EditBox.setFocused 的 HEAD <b>无条件</b>发 EDIT_OPEN / EDIT_CLOSE
 *   (已核对其 mixin 的字节码:只有一个 selected 分支,没有任何去重)
 *   → 收方改自己的状态机并通知监听者(那才是真正开关 IME 的地方)
 *   → 每帧一次 = 每秒踢 60 脚:正在拼的中文还没上屏就被重置
 *   → 表现:英文字母打得进,中文一个都上不去;香草聊天框里永远正常
 * </pre>
 *
 * <p>香草自己就是边沿的(点一下一次、失焦一次),这个测试要的就是"我们也是"。
 */
class TextFieldInputMethodTest {

    /** 记账用的假宿主:只关心"被通知了几次"。 */
    private static final class CountingInput implements TextInput {
        final List<Boolean> focusCalls = new ArrayList<>();
        int clicks;
        int renders;
        int[] bounds;
        int[] renderedBounds;
        boolean visible = true;
        boolean enabled = true;
        boolean backgroundAlreadyDrawn;
        Consumer<String> onChange;
        private String value;
        private boolean focused;

        CountingInput(String initial) {
            this.value = initial;
        }

        @Override public String text() { return value; }
        @Override public void setText(String s) { value = s == null ? "" : s; }
        @Override public void setCursor(int pos) {}
        @Override public int cursor() { return value.length(); }
        @Override public boolean focused() { return focused; }
        @Override public void setFocused(boolean f) { focused = f; focusCalls.add(f); }
        @Override public void moveTo(int x, int y, int w, int h) {
            bounds = new int[]{x, y, w, h};
        }
        @Override public void clicked(double mx, double my) { clicks++; }
        @Override public void setVisible(boolean visible) { this.visible = visible; }
        @Override public void setEnabled(boolean enabled) { this.enabled = enabled; }
        @Override public void render(com.dwinovo.numen.api.client.ui.IDrawSurface s,
                                     int mouseX, int mouseY, long nowMs) {
            renders++;
            renderedBounds = bounds.clone();
            backgroundAlreadyDrawn = !((FakeSurface) s).rects.isEmpty();
        }

        void type(String text) {
            value = text;
            onChange.accept(text);
        }
    }

    private static TextField fieldWith(UiRoot root, CountingInput host) {
        root.setInputFactory((initial, onChange) -> {
            host.onChange = onChange;
            return host;
        });
        TextField f = root.add(new TextField(host.text(), v -> { }));
        f.setBounds(0, 0, 100, 14);
        return f;
    }

    @Test
    void focusIsAnnouncedOnceNotEveryFrame() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("hi");
        TextField f = fieldWith(root, host);
        root.mouseClicked(5, 5, 0);            // 点击获焦
        assertTrue(f.isFocused());

        FakeSurface s = new FakeSurface();
        for (int i = 0; i < 10; i++) {
            f.render(s, C, 0, 0, 0);
        }
        assertEquals(1, host.focusCalls.size(),
                "十帧只许说一次 —— 每帧重申一次会把输入法的状态机每秒踢 60 脚,"
                        + "正在拼的中文还没上屏就被重置");
        assertEquals(Boolean.TRUE, host.focusCalls.get(0));
    }

    @Test
    void losingFocusIsAnnouncedExactlyOnce() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("hi");
        TextField f = fieldWith(root, host);
        root.mouseClicked(5, 5, 0);
        FakeSurface s = new FakeSurface();
        f.render(s, C, 0, 0, 0);               // 一次"拿到焦点"
        root.mouseClicked(500, 500, 0);        // 点别处 → 失焦
        f.render(s, C, 0, 0, 0);
        f.render(s, C, 0, 0, 0);
        assertEquals(2, host.focusCalls.size(), "拿到 + 失去,各一次");
        assertEquals(Boolean.FALSE, host.focusCalls.get(1));
    }

    @Test
    void aClickIsForwardedToTheHost() {
        // 输入法在 EditBox.onClick 里跟踪插入符、也在这里开一次会话。
        // NumenUI 先吃到点击就 return true,不重放的话那一路事件根本传不到真控件。
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("hi");
        TextField f = fieldWith(root, host);
        root.mouseClicked(5, 5, 0);
        assertEquals(1, host.clicks, "点一下要转一下");
        assertTrue(f.isFocused());
    }

    @Test
    void initialFocusReachesTheHostBeforeTheFirstFrame() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        assertTrue(host.focused(), "开屏就能编辑,不能等一帧渲染才接上输入法");
    }

    @Test
    void hidingAFieldClosesTheInputSessionWithoutRendering() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("draft");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        field.render(new FakeSurface(), C, 0, 0, 0);

        field.setVisible(false);
        field.setVisible(false);
        assertFalse(host.focused(), "隐藏控件不会再 render,必须立即结束宿主会话");
        assertEquals(List.of(true, false), host.focusCalls);
    }

    @Test
    void disablingAFieldClosesItsInputSessionAndReenableRestoresIt() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("draft");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        field.render(new FakeSurface(), C, 0, 0, 0);

        field.setEnabled(false);
        assertFalse(host.focused());
        field.setEnabled(true);
        field.setEnabled(true);
        assertTrue(host.focused());
        assertEquals(List.of(true, false, true), host.focusCalls);
    }

    @Test
    void clearingTheRootClosesTheOldInputSession() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("draft");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        field.render(new FakeSurface(), C, 0, 0, 0);

        root.clear();
        assertFalse(host.focused(), "重建前先通知旧宿主失焦,不能只丢掉控件树");
        assertFalse(field.isFocused());
        assertEquals(List.of(true, false), host.focusCalls);
    }

    @Test
    void changingBoundsUpdatesTheHostBeforeTheNextFrame() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        field.render(new FakeSurface(), C, 0, 0, 0);
        int oldX = host.bounds[0];
        int oldY = host.bounds[1];

        field.setBounds(40, 60, 100, 14);
        assertEquals(oldX + 40, host.bounds[0]);
        assertEquals(oldY + 60, host.bounds[1]);
    }

    @Test
    void hostedNumericValueUsesTheLiveTextInsteadOfTheInitialValue() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("8080");
        TextField field = fieldWith(root, host).numeric();
        host.type("9090");
        assertEquals(9090, field.intValue(-1));
    }

    @Test
    void hostedEditingClearsValidationErrors() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        field.setError("required");
        host.type("fixed");
        assertFalse(field.hasError());
    }

    @Test
    void rightClickIsNotReplayedAsALeftClick() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        assertFalse(field.mouseClicked(5, 5, 1));
        assertEquals(0, host.clicks);
    }

    @Test
    void nativeRenderUsesTheCurrentBoundsBeforeTheCustomBackground() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        field.setBounds(40, 60, 100, 14);
        field.render(new FakeSurface(), C, 0, 0, 0);

        assertEquals(1, host.renders);
        assertEquals(host.bounds[0], host.renderedBounds[0]);
        assertEquals(host.bounds[1], host.renderedBounds[1]);
        assertFalse(host.backgroundAlreadyDrawn, "宿主挂钩在自绘之前执行,可见像素只归自绘");
    }

    @Test
    void showingAHiddenFieldRestoresItsExistingFocusIntent() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        field.setVisible(false);
        assertFalse(host.visible);
        field.setVisible(true);
        assertTrue(host.visible);
        assertTrue(host.focused());
        assertEquals(List.of(true, false, true), host.focusCalls);
    }

    @Test
    void clearingTheRootDeactivatesTheOldHostAndPreservesItsDraft() {
        UiRoot root = new UiRoot();
        CountingInput host = new CountingInput("before");
        TextField field = fieldWith(root, host);
        root.requestFocus(field);
        host.type("draft");
        root.clear();

        assertFalse(host.visible);
        assertFalse(host.enabled);
        assertEquals("draft", field.value());
        assertTrue(field.visible(), "清树不能改控件自身的可见性,调用方可能重新使用它");
        root.setInputFactory(null);
        root.add(field);
        root.requestFocus(field);
        assertTrue(root.charTyped('x'));
        assertEquals("draftx", field.value());
    }
}
