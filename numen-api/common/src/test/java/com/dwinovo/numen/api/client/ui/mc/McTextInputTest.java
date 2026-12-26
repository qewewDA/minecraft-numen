package com.dwinovo.numen.api.client.ui.mc;

import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McTextInputTest {

    @AfterEach
    void unmount() {
        McTextInput.mountVia(null, null);
    }

    @Test
    void repeatedFocusDoesNotRefocusTheScreen() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<GuiEventListener> focused = new AtomicReference<>();
        McTextInput.mountVia(widget -> {}, next -> {
            calls.incrementAndGet();
            GuiEventListener old = focused.getAndSet(next);
            if (old != null) old.setFocused(false);
            if (next != null) next.setFocused(true);
        });
        McTextInput input = new McTextInput(null, "", value -> {});

        input.setFocused(true);
        input.setFocused(true);
        assertTrue(input.focused());
        assertEquals(1, calls.get(), "Screen.setFocused 同一控件会先失焦再获焦,不能重放");
    }

    private static AtomicReference<GuiEventListener> mountScreenFocus() {
        AtomicReference<GuiEventListener> focused = new AtomicReference<>();
        McTextInput.mountVia(widget -> {}, next -> {
            GuiEventListener old = focused.getAndSet(next);
            if (old != null) old.setFocused(false);
            if (next != null) next.setFocused(true);
        }, focused::get);
        return focused;
    }

    @Test
    void losingFocusClearsTheScreensKeyboardTarget() {
        AtomicReference<GuiEventListener> focused = mountScreenFocus();
        McTextInput input = new McTextInput(null, "", value -> {});
        input.setFocused(true);
        input.setFocused(false);
        assertFalse(input.focused());
        assertNull(focused.get());
    }

    @Test
    void anOldFieldsBlurDoesNotClearTheNewFieldsFocus() {
        AtomicReference<GuiEventListener> focused = mountScreenFocus();
        McTextInput old = new McTextInput(null, "", value -> {});
        McTextInput next = new McTextInput(null, "", value -> {});
        old.setFocused(true);
        next.setFocused(true);
        old.setFocused(false);
        assertSame(next.widget(), focused.get());
        assertTrue(next.focused());
    }

    @Test
    void hiddenHostStopsReceivingCharacters() {
        AtomicReference<GuiEventListener> focused = mountScreenFocus();
        McTextInput input = new McTextInput(null, "", value -> {});
        input.setFocused(true);
        input.setVisible(false);
        assertFalse(input.widget().visible);
        assertFalse(input.widget().charTyped('x', 0));
        assertNull(focused.get());
    }

    @Test
    void disabledHostStopsReceivingCharacters() {
        AtomicReference<GuiEventListener> focused = mountScreenFocus();
        McTextInput input = new McTextInput(null, "", value -> {});
        input.setFocused(true);
        input.setEnabled(false);
        assertFalse(input.widget().active);
        assertFalse(input.widget().charTyped('x', 0));
        assertNull(focused.get());
    }

    private static final class RecordingGraphics extends GuiGraphics {
        final List<String> events = new ArrayList<>();
        boolean emptyClip;
        boolean failDrawing;

        RecordingGraphics() {
            super(null, null);
        }

        @Override
        public void enableScissor(int left, int top, int right, int bottom) {
            assertEquals(left, right);
            assertEquals(top, bottom);
            emptyClip = true;
            events.add("push");
        }

        @Override
        public void disableScissor() {
            emptyClip = false;
            events.add("pop");
        }

        @Override
        public void flush() {
            events.add(emptyClip ? "flush-empty" : "flush-parent");
        }

        @Override
        public int drawString(Font font, String text, int x, int y, int color) {
            events.add(emptyClip ? "draw-empty" : "draw-parent");
            if (failDrawing) throw new IllegalStateException("draw failed");
            return x;
        }
    }

    private static McTextInput focusedEmptyInput() {
        Font font = new Font(id -> null, false);
        McTextInput input = new McTextInput(font, "", value -> {});
        input.moveTo(100, 100, 100, input.lineHeight());
        input.setFocused(true);
        return input;
    }

    @Test
    void nativeRenderingIsClippedAndFlushedBeforeTheParentClipIsRestored() {
        RecordingGraphics graphics = new RecordingGraphics();
        McTextInput input = focusedEmptyInput();
        input.render(new McDrawSurface(graphics, null, 1f, 1f), 0, 0, 0);
        assertEquals(List.of("flush-parent", "push", "draw-empty", "flush-empty", "pop"),
                graphics.events, "运行插入符挂钩,但不让原版文字或光标输出像素");
        assertFalse(graphics.emptyClip);
    }

    @Test
    void aNativeRenderFailureStillFlushesAndRestoresTheParentClip() {
        RecordingGraphics graphics = new RecordingGraphics();
        graphics.failDrawing = true;
        McTextInput input = focusedEmptyInput();
        assertThrows(IllegalStateException.class,
                () -> input.render(new McDrawSurface(graphics, null, 1f, 1f), 0, 0, 0));
        assertEquals(List.of("flush-parent", "push", "draw-empty", "flush-empty", "pop"),
                graphics.events);
        assertFalse(graphics.emptyClip);
    }
}
