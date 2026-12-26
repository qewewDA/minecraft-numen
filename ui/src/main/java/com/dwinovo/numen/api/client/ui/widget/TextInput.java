package com.dwinovo.numen.api.client.ui.widget;

import com.dwinovo.numen.api.client.ui.IDrawSurface;

/**
 * 真正管文本编辑的那个东西——由<b>宿主</b>提供。
 *
 * <h2>为什么要把编辑权交出去</h2>
 * 文本输入不只是"把字符塞进字符串":光标、选区、剪贴板,尤其是<b>输入法</b>,
 * 都是操作系统那一层的事。自绘一个输入框等于把整个输入法生态挡在门外——
 * 输入法辅助模组(IMBlocker 一类)靠给<b>已知控件</b>的 charTyped 注入 mixin 来
 * 判断"现在该不该开输入法",认不出的控件就一直按"不在输入框里"处理,强制关着,
 * 表现是无论如何都只能输入英文。
 *
 * <p>所以分工是:{@link TextField} 只管<b>画</b>(边框、遮罩点、占位符、token 高亮、
 * 视窗滚动),编辑交给宿主的真控件。外观一个像素不变,输入法照常认得出来。
 *
 * <h2>本模块保持零 MC 依赖</h2>
 * 这个接口只说"文本、光标、焦点、摆在哪",一个 Minecraft 类都不提。实现住在宿主侧
 * (客户端的 {@code client.ui.mc}),和 {@code IDrawSurface}、剪贴板同一个路子。
 */
public interface TextInput {

    String text();

    void setText(String s);

    /** 光标在第几个字符前。画光标竖线与算视窗要用。 */
    int cursor();

    /**
     * 选区的另一头:选中的是它与 {@link #cursor} 之间的那一段(哪头在前都可能);等于光标 = 什么都没选中。
     * 选区由宿主的真控件管(全选、Shift 加方向键、双击、拖选),{@link TextField} 只照它画那一层底。
     */
    default int selectionAnchor() {
        return cursor();
    }

    /** 把光标放到 {@code pos}(夹在文本范围内),不选中任何东西。 */
    void setCursor(int pos);

    boolean focused();

    /** 焦点是边沿事件;重复声明同一状态不能重置输入法会话。 */
    void setFocused(boolean f);

    default void setVisible(boolean visible) {}

    default void setEnabled(boolean enabled) {}

    /** 与宿主画布一致的行高,让首次绘制前的点击也有正确几何。 */
    default int lineHeight() { return 9; }

    /**
     * 把真控件摆到文字的矩形上,必须先于宿主渲染和点击。
     *
     * <p>候选窗跟着插入符走,插入符坐标来自这个矩形。
     */
    void moveTo(int x, int y, int w, int h);

    /**
     * 运行真控件的渲染挂钩,不输出宿主像素;可见外观由 TextField 负责。
     * 不能交给屏幕的提前渲染通道,否则插入符坐标落后一帧。
     */
    default void render(IDrawSurface surface, int mouseX, int mouseY, long nowMs) {}

    /**
     * 只收数字。<b>必须转交给宿主</b>:绑定之后 {@code charTyped} 那条路不走了,
     * 过滤留在本控件里等于没有——端口号那种框会开始收字母。
     */
    default void setNumericOnly(boolean on) {}

    /**
     * 这个框被点了一下。<b>必须转交给宿主</b>,和 {@link #setNumericOnly} 同一条理由:
     * 点击在 NumenUI 这边就被吃掉了(NumenUI 先跑,处理了就 return true),
     * 真控件永远等不到 {@code EditBox.mouseClicked},而输入法正是在
     * {@code EditBox.onClick} 里跟踪插入符的——候选窗跟着插入符走,收不到这一下,
     * 候选窗就定在它最后一次知道的位置(通常是屏幕角落),打得出字但没法选词。
     *
     * <p>反过来说,自绘输入框挡住的从来不只是"字符",还有<b>点击</b>这一路事件。
     */
    default void clicked(double mx, double my) {}
}
