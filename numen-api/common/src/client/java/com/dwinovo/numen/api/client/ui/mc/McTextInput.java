package com.dwinovo.numen.api.client.ui.mc;

import com.dwinovo.numen.api.client.ui.widget.TextInput;
import com.dwinovo.numen.api.client.ui.IDrawSurface;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.CommonComponents;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 用一个<b>真的 {@link EditBox}</b> 给 NumenUI 的文本框当引擎。
 *
 * <h2>为什么非得是真的 EditBox</h2>
 * 输入法辅助模组(IMBlocker 一类)靠给<b>已知控件</b>的 {@code charTyped} 注入 mixin
 * 来判断"此刻该不该开输入法"。它认得香草的 EditBox;认不出的控件就一直按
 * "不在输入框里"处理、把输入法强制关着——表现是无论如何都只能输入英文,而且玩家
 * 手动切也没用,下一帧又被关回去。自绘的输入框就撞在这上面。
 *
 * <p>顺带白拿一整套香草行为:Home/End、Shift 选区、Ctrl+方向键按词跳、双击选词、
 * Ctrl+X。自绘那版只有 Ctrl+A/C/V 三个键。
 *
 * <h2>四个落点,不是两个</h2>
 * 输入法认一个输入框,靠的<b>不是</b>"它是不是 EditBox"这一件事。以
 * ContingameIME 1.0.7(Forge 1.20.1)的 refmap 为证,它只挂钩四个方法:
 *
 * <pre>
 *   EditBox.setFocused(boolean)   ← 开关会话、上焦点
 *   EditBox.onClick(double,double)← 跟踪插入符(候选窗跟着插入符走)
 *   EditBox.renderWidget(...)     ← 更新输入法插入符位置
 *   Math.floor(double)            ← 它自己算坐标用
 * </pre>
 *
 * <p>本类给出的是<b>前三路都得通</b>:
 * <ul>
 *   <li>{@link #setFocused} —— 焦点给控件自己<b>和</b>屏幕;</li>
 *   <li>{@link #clicked} —— NumenUI 先吃点击就 return true,这一路会断,必须重放;</li>
 *   <li>{@link #render} —— 自绘输入框摆好当帧几何后,显式运行真控件的渲染挂钩。</li>
 * </ul>
 * 只做前两路(这正是本类最初的样子)的表现很具体:<b>字打得进去,候选窗不跟人走、
 * 或者干脆不出现</b>——因为"能不能收到字符"和"输入法认不认得这个框"是两件事。
 *
 * <h2>多画一遍了吗</h2>
 * 真控件只进事件树;TextField 调度其渲染挂钩,空裁剪禁止原版文字与光标输出像素。
 * 不靠屏幕先画一遍,避免插入符使用上一帧的坐标或快捷对话根本没有运行挂钩。
 *
 * <p>真控件的 visible/active 跟随自绘输入框;隐藏或禁用时关闭输入会话。
 */
public final class McTextInput implements TextInput {

    /**
     * 上限给足。{@code EditBox} 的默认 {@code maxLength} 是 <b>32</b>——不改的话
     * 任何一条 API 密钥都会被<b>静默截断</b>,比填不进去更难查。
     */
    private static final int MAX_LEN = 32768;

    /**
     * 当前屏幕把真控件挂上去的那个口。由 {@code Screen} 开屏装上、关屏卸掉——
     * 所以它是<b>屏幕作用域</b>的,不是全局状态(Minecraft 同时只有一个 Screen)。
     *
     * <p>为什么不让每个面板自己传:面板拿不到宿主——它们的 host 既不是字段也不在
     * build 的参数里。硬要传就得改十个面板的签名,而那和"换个输入引擎"没有关系。
     */
    private static java.util.function.Consumer<net.minecraft.client.gui.components.AbstractWidget> mounter;

    /**
     * 屏幕交出键盘焦点的那个口。<b>由屏幕自己提供,不去查"当前 Screen"</b>——
     * 那个入口跨版本会变(26.x 上它挪到了 {@code Minecraft.gui} 底下),而这个类要活在
     * 十三条分支上。屏幕自己调 {@code this::setFocused} 一律成立。
     */
    private static java.util.function.Consumer<net.minecraft.client.gui.components.events.GuiEventListener> focuser;

    private static Supplier<net.minecraft.client.gui.components.events.GuiEventListener> focusedWidget;

    /** 开屏装上;传 null 卸掉。没装的时候输入框退回纯内存模式,打字照常。 */
    public static void mountVia(java.util.function.Consumer<net.minecraft.client.gui.components.AbstractWidget> m,
                                java.util.function.Consumer<net.minecraft.client.gui.components.events.GuiEventListener> f) {
        mountVia(m, f, null);
    }

    public static void mountVia(java.util.function.Consumer<net.minecraft.client.gui.components.AbstractWidget> m,
                                java.util.function.Consumer<net.minecraft.client.gui.components.events.GuiEventListener> f,
                                Supplier<net.minecraft.client.gui.components.events.GuiEventListener> getFocused) {
        mounter = m;
        focuser = f;
        focusedWidget = getFocused;
    }

    /** 交给 {@code UiRoot.setInputFactory} 的那个工厂。 */
    public static java.util.function.BiFunction<String, Consumer<String>, TextInput> factory() {
        return (initial, onChange) -> {
            var m = mounter;
            if (m == null) return null;   // 不在受支持的屏幕里,保持纯内存
            var in = new McTextInput(net.minecraft.client.Minecraft.getInstance().font, initial, onChange);
            m.accept(in.widget());
            // 宿主被重建 = 旧的 EditBox 被丢掉 = 输入法收到 EDIT_CLOSE = 正在拼的字没了。
            // 这条日志就是为了回答"输入框到底有没有在被重建",不靠猜。
            com.dwinovo.numen.api.Constants.LOG.debug("[numen-ime] 新建输入框宿主 #{}",
                    System.identityHashCode(in.box));
            return in;
        };
    }

    /**
     * 香草 1.20.1 的 {@code AbstractWidget} 只有 {@code setWidth},<b>没有 {@code setHeight}</b>
     * ——高度除了构造那一刻就只能由子类直接写那个 protected 字段(已核对字节码)。
     * 而输入法要用高度算插入符那一行(候选窗贴着插入符),所以这里补上那个口。
     */
    private static final class SizedEditBox extends EditBox {
        SizedEditBox(Font font) {
            super(font, 0, 0, 1, 1, CommonComponents.EMPTY);
        }

        void resize(int w, int h) {
            setWidth(Math.max(1, w));
            this.height = Math.max(1, h);
        }
    }

    private final SizedEditBox box;
    private final int lineHeight;
    private boolean numericOnly;
    private boolean reverting;
    private String lastGood = "";

    public McTextInput(Font font, String initial, Consumer<String> onChange) {
        this.box = new SizedEditBox(font);
        this.lineHeight = font == null ? 9 : font.lineHeight + 2;
        box.setMaxLength(MAX_LEN);
        box.setBordered(false);
        box.setValue(initial == null ? "" : initial);
        this.lastGood = box.getValue();
        box.setResponder(v -> {
            if (reverting) return;              // 自己退回去触发的那一次,不再往下传
            if (numericOnly && !v.chars().allMatch(Character::isDigit)) {
                reverting = true;
                box.setValue(lastGood);         // 退回上一个合规值
                reverting = false;
                return;
            }
            lastGood = v;
            onChange.accept(v);
        });
    }

    /** 交给宿主屏幕去 {@code addWidget} / {@code setFocused} 的那个控件。 */
    public EditBox widget() {
        return box;
    }

    @Override
    public String text() {
        return box.getValue();
    }

    @Override
    public void setText(String s) {
        box.setValue(s == null ? "" : s);   // 香草的 setValue 自带"光标去末尾"
    }

    @Override
    public int cursor() {
        return box.getCursorPosition();
    }

    @Override
    public int selectionAnchor() {
        return ((com.dwinovo.numen.api.mixin.inject.EditBoxAccessor) widget()).numen$highlightPos();
    }

    @Override
    public void setCursor(int pos) {
        int at = Math.max(0, Math.min(pos, box.getValue().length()));
        box.setCursorPosition(at);
        box.setHighlightPos(at);
    }

    @Override
    public boolean focused() {
        return box.isFocused();
    }

    @Override
    public int lineHeight() {
        return lineHeight;
    }

    @Override
    public void setVisible(boolean visible) {
        if (!visible) setFocused(false);
        box.visible = visible;
    }

    @Override
    public void setEnabled(boolean enabled) {
        if (!enabled) setFocused(false);
        box.active = enabled;
        box.setEditable(enabled);
    }

    @Override
    public void render(IDrawSurface surface, int mouseX, int mouseY, long nowMs) {
        if (surface instanceof McDrawSurface mc) {
            var graphics = mc.graphics();
            // 先结清父级绘制,再以空裁剪运行挂钩;密钥遮罩不能依赖后画背景覆盖明文。
            graphics.flush();
            graphics.enableScissor(0, 0, 0, 0);
            try {
                box.render(graphics, mouseX, mouseY, 0);
            } finally {
                try {
                    // 原版文字必须在空裁剪下结算,不能留到恢复父级裁剪之后才画。
                    graphics.flush();
                } finally {
                    graphics.disableScissor();
                }
            }
        }
    }

    /**
     * 焦点要<b>同时</b>给控件自己和屏幕。
     *
     * <p>只调 {@code box.setFocused(true)} 是不够的:那只设控件自己的标志位,而香草
     * 分发字符走的是 {@code Screen.getFocused()}——屏幕不认这个控件,
     * {@code super.charTyped} 就找不到接收者,字打不进去。
     *
     * <h2>这是边沿事件,不是电平</h2>
     * 调用方<b>只能在焦点真的变了时调</b>({@code TextField.render} 已按这条改)。
     * 香草自己就是边沿的:点一下一次、失焦一次。而输入法把状态机挂在这个方法上——
     * ContingameIME 在 {@code EditBox.setFocused} 的 HEAD 无条件发
     * {@code EDIT_OPEN}/{@code EDIT_CLOSE},收方会改状态并通知监听者(那才是真正
     * 开关 IME 的地方)。每帧重申一次等于每秒踢它 60 脚:正在拼的中文还没上屏就被
     * 重置,而英文照打不误——"中文一个都上不去"就是这么来的。
     */
    @Override
    public void setFocused(boolean f) {
        boolean was = box.isFocused();
        var fc = focuser;
        var getFocused = focusedWidget;
        // Screen.setFocused 会自动通知控件,且同一控件也会先关后开;不能两层都写一次。
        if (fc != null) {
            if (f && (getFocused != null ? getFocused.get() != box : !was)) {
                fc.accept(box);
            } else if (!f && getFocused != null && getFocused.get() == box) {
                fc.accept(null);
            }
        }
        if (box.isFocused() != f) box.setFocused(f);
        if (was != f) {
            // 只在边沿打:一次交互几行,不吵。输入法的会话就是被这个事件开关的,
            // 所以"打一半丢了"要查的第一条账就是这里有没有多出来的 CLOSE。
            com.dwinovo.numen.api.Constants.LOG.debug("[numen-ime] 焦点 {} → {} (#{})",
                    was, f, System.identityHashCode(box));
        }
    }

    /**
     * 只收数字。<b>自己拦,不用 {@code EditBox.setFilter}</b>——那个口 26.x 上没有了,
     * 而这个类要活在十三条分支上。在回调里把不合规的改动退回去,效果一样。
     */
    @Override
    public void setNumericOnly(boolean on) {
        this.numericOnly = on;
    }

    /**
     * 点了输入框:在真控件上重放这一下。
     *
     * <p>{@code EditBox.mouseClicked} → {@code onClick} 是输入法跟踪插入符的地方
     * (ContingameIME 直接挂钩了 {@code EditBox.m_onClick} — 见它的 refmap)。
     * NumenUI 先吃到点击就 return true,这一路根本传不到这里,于是候选窗永远停在
     * 它最后一次知道的位置。点击坐标是屏幕坐标,与真控件的坐标系同一个——
     * 真控件每帧被摆在输入框那个矩形上({@link #moveTo}),所以落点是对的。
     */
    @Override
    public void clicked(double mx, double my) {
        if (!box.visible || !box.active) return;
        // 自绘边框与留白也属于输入框,把这些落点钳进原版文字矩形再重放。
        mx = Math.max(box.getX(), Math.min(mx, box.getX() + box.getWidth() - 1));
        my = Math.max(box.getY(), Math.min(my, box.getY() + box.getHeight() - 1));
        com.dwinovo.numen.api.Constants.LOG.debug("[numen-ime] 点击重放 ({}, {}) → 命中 {}",
                (int) mx, (int) my, box.isMouseOver(mx, my));
        box.mouseClicked(mx, my, 0);
    }

    /**
     * 把真控件摆到这个矩形上。<b>高度也要摆</b>:输入法用它算插入符那一行
     * (候选窗贴着插入符),而 {@code EditBox} 出生时是 1×1——高度不跟着走的话,
     * 它算出来的行永远在字段顶边那一像素上。
     */
    @Override
    public void moveTo(int x, int y, int w, int h) {
        if (x == lastX && y == lastY && w == lastW && h == lastH) return;
        // 位置只在真的变了时说一句:输入法候选窗跟着这个矩形走,它要是每帧乱跳,
        // 候选窗就会跟着乱跳 —— 那正是"框突然不见了"的一种可能。
        com.dwinovo.numen.api.Constants.LOG.debug("[numen-ime] 宿主摆位 {}x{}+{},{} → {}x{}+{},{} (#{})",
                lastW, lastH, lastX, lastY, w, h, x, y, System.identityHashCode(box));
        lastX = x;
        lastY = y;
        lastW = w;
        lastH = h;
        box.setPosition(x, y);
        box.resize(w, h);
    }

    /** 缓存摆位,不对稳定几何反复调用原版 setter。 */
    private int lastX = Integer.MIN_VALUE, lastY = Integer.MIN_VALUE;
    private int lastW = Integer.MIN_VALUE, lastH = Integer.MIN_VALUE;
}
