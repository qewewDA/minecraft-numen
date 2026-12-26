package com.dwinovo.numen.api.client.screen.chat;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.language.I18n;

import java.util.function.Consumer;

/** 用游戏界面的坐标选区。放开鼠标后的第一帧在画面板和选框之前取图。 */
final class RegionPicker {
    record Bounds(int x, int y, int w, int h) {}
    private final int width, height;
    private boolean dragging, ready, closed;
    private double startX, startY, endX, endY;

    RegionPicker(int width, int height) {
        this.width = width;
        this.height = height;
    }

    static Bounds bounds(double x0, double y0, double x1, double y1, int w, int h, int pixelsW, int pixelsH) {
        if (w < 1 || h < 1 || pixelsW < 1 || pixelsH < 1
                || !Double.isFinite(x0) || !Double.isFinite(x1)
                || !Double.isFinite(y0) || !Double.isFinite(y1)) return null;
        double l = Math.max(0, Math.min(x0, x1)), r = Math.min(w, Math.max(x0, x1));
        double top = Math.max(0, Math.min(y0, y1)), bottom = Math.min(h, Math.max(y0, y1));
        if (r - l < 2 || bottom - top < 2) return null;
        int x = (int) Math.floor(l * pixelsW / w), y = (int) Math.floor(top * pixelsH / h);
        int right = Math.min(pixelsW, (int) Math.ceil(r * pixelsW / w));
        int lower = Math.min(pixelsH, (int) Math.ceil(bottom * pixelsH / h));
        return new Bounds(x, y, right - x, lower - y);
    }

    void down(double x, double y, int button) {
        if (button == 1) closed = true;
        if (button != 0 || ready || closed) return;
        dragging = true;
        startX = x;
        startY = y;
    }

    void up(double x, double y, int button) {
        if (!dragging || button != 0 || closed) return;
        dragging = false;
        endX = x;
        endY = y;
        ready = bounds(startX, startY, x, y, width, height, width, height) != null;
    }

    boolean render(GuiGraphics g, int mx, int my, Consumer<NativeImage> accept) {
        var client = Minecraft.getInstance();
        if (closed || width != client.getWindow().getGuiScaledWidth()
                || height != client.getWindow().getGuiScaledHeight()) return false;
        if (ready) {
            g.flush();
            try (NativeImage frame = Screenshot.takeScreenshot(client.getMainRenderTarget())) {
                var area = bounds(startX, startY, endX, endY, width, height, frame.getWidth(), frame.getHeight());
                if (area != null && area.w > 0 && area.h > 0) {
                    NativeImage crop = new NativeImage(area.w, area.h, false);
                    try {
                        frame.copyRect(crop, area.x, area.y, 0, 0, area.w, area.h, false, false);
                        accept.accept(crop);
                    } catch (RuntimeException ex) {
                        crop.close();
                        throw ex;
                    }
                }
            }
            return false;
        }
        Bounds box = dragging ? bounds(startX, startY, mx, my, width, height, width, height) : null;
        int shade = 0x77000000;
        if (box == null) g.fill(0, 0, width, height, 0x33000000);
        else {
            int x = box.x, y = box.y, right = x + box.w, bottom = y + box.h;
            g.fill(0, 0, width, y, shade);
            g.fill(0, bottom, width, height, shade);
            g.fill(0, y, x, bottom, shade);
            g.fill(right, y, width, bottom, shade);
            g.renderOutline(x, y, box.w, box.h, 0xff7edaca);
        }
        g.drawCenteredString(client.font, I18n.get("numen.chat.crop"), width / 2, 8, 0xffffffff);
        return true;
    }
}
