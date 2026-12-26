package com.dwinovo.numen.api.client.command;

import com.dwinovo.numen.api.client.ui.part.ProfilePane.Marker;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/** 一次主动查询的一致展示，取样后玩家走动不会让旧坐标被当作实时相对位置。 */
public record LocalReport(String dimension, long sampled, int radius, String companion, List<Marker> markers,
                          List<String> lines) {
    static final int PAGE = 4;
    private static final Gson JSON = new Gson();
    private record Pin(BlockPos at, Marker.Kind kind) {}

    public int pages() {
        return Math.max(1, (lines.size() + PAGE - 1) / PAGE);
    }

    public String note(int page, long now) {
        int start = Math.min(Math.max(0, page), pages() - 1) * PAGE;
        var out = new ArrayList<String>();
        out.add(tr("age", dimension, Math.max(0, now - sampled) / 1000));
        out.add(tr("legend", radius));
        out.add(companion);
        if (lines.isEmpty()) out.add(tr("empty"));
        else out.addAll(lines.subList(start, Math.min(start + PAGE, lines.size())));
        return String.join("\n", out);
    }

    static LocalReport read(Object result, String dimension, BlockPos owner, BlockPos her, long sampled) {
        JsonObject root = JSON.toJsonTree(result).getAsJsonObject();
        var pins = new ArrayList<Pin>();
        pins.add(new Pin(her, Marker.Kind.COMPANION));
        var lines = new ArrayList<String>();
        for (var row : rows(root, "orders")) {
            BlockPos dest = position(row.getAsJsonObject("chest"));
            pins.add(new Pin(dest, Marker.Kind.TASK));
            String phase = tr(flag(row, "finished") ? "done" : flag(row, "next") ? "next" : "queued");
            lines.add(tr("order", phase, label(row, "name"), label(row, "item"), n(row, "count"),
                    n(row, "made"), rows(row, "products").size(), n(row, "put"), n(row, "surplus"))
                    + "\n" + point(owner, dest));
        }
        for (var row : rows(root, "stock")) {
            BlockPos pos = position(row.getAsJsonObject("pos"));
            pins.add(new Pin(pos, Marker.Kind.STOCK));
            String amount = flag(row, "checked") ? Integer.toString(n(row, "available")) : tr("unknown");
            int shortage = shortage(flag(row, "checked"), n(row, "available"), n(row, "carried"), n(row, "keep"));
            lines.add(tr("stock", label(row, "item"), amount, n(row, "carried"), n(row, "keep"))
                    + (shortage == 0 ? "" : "\n" + tr("shortage", shortage))
                    + "\n" + point(owner, pos));
        }
        for (var row : rows(root, "projects")) {
            lines.add(tr("project", label(row, "name"), n(row, "completed"), n(row, "total"), n(row, "workers")));
        }
        for (var row : rows(root, "duties")) {
            lines.add(tr("duty", label(row, "work"), label(row, "worker")));
        }
        int radius = 8;
        for (var pin : pins) {
            radius = Math.max(radius, Math.max(Math.abs(pin.at.getX() - owner.getX()),
                    Math.abs(pin.at.getZ() - owner.getZ())));
        }
        var marks = new ArrayList<Marker>();
        for (var pin : pins) {
            marks.add(new Marker((pin.at.getX() - owner.getX()) / (double) radius,
                    (pin.at.getZ() - owner.getZ()) / (double) radius, pin.kind));
        }
        return new LocalReport(dimension, sampled, radius, tr("companion", point(owner, her)),
                List.copyOf(marks), List.copyOf(lines));
    }

    private static List<JsonObject> rows(JsonObject root, String key) {
        if (!root.has(key)) throw new IllegalArgumentException("Missing field " + key);
        var data = root.get(key);
        List<JsonObject> out = new ArrayList<>();
        if (data.isJsonArray()) {
            for (JsonElement e : data.getAsJsonArray()) {
                out.add(e.isJsonObject() ? e.getAsJsonObject() : new JsonObject());
            }
        } else {
            var map = data.getAsJsonObject();
            for (int i = 1; i <= map.size(); i++) {
                var value = map.get(Integer.toString(i));
                if (value == null) throw new IllegalArgumentException("Unexpected field " + key);
                out.add(value.isJsonObject() ? value.getAsJsonObject() : new JsonObject());
            }
        }
        return out;
    }

    private static BlockPos position(JsonObject pos) {
        return new BlockPos(n(pos, "x"), n(pos, "y"), n(pos, "z"));
    }

    private static String label(JsonObject obj, String key) {
        String label = obj.get(key).getAsString().replaceAll("[\\p{Cntrl}§]", " ");
        return label.length() > 128 ? label.substring(0, 128) + "…" : label;
    }

    private static int n(JsonObject row, String name) {
        return row.get(name).getAsBigDecimal().intValueExact();
    }

    private static boolean flag(JsonObject row, String key) {
        return row.get(key).getAsBoolean();
    }

    static int shortage(boolean checked, int available, int carried, int keep) {
        if (!checked || available < 0) return 0;
        return Math.max(0, keep - carried - available);
    }

    static String point(BlockPos origin, BlockPos dest) {
        int dx = dest.getX() - origin.getX(), dz = dest.getZ() - origin.getZ();
        int sector = Math.floorMod((int) Math.round(Math.atan2(dx, -dz) * 4 / Math.PI), 8);
        String arrow = dx == 0 && dz == 0 ? "·" : "↑↗→↘↓↙←↖".substring(sector, sector + 1);
        return tr("position", arrow, Math.round(Math.hypot(dx, dz)), dest.getX(), dest.getY(), dest.getZ());
    }

    static String tr(String key, Object... args) {
        return I18n.get("numen.local." + key, args);
    }
}
