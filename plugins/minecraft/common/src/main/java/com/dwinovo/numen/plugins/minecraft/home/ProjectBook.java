package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.plugins.minecraft.SavedDataAccess;
import com.dwinovo.numen.plugins.minecraft.build.Design;
import com.dwinovo.numen.script.ApiError;
import com.dwinovo.numen.script.ErrorKind;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * 一位主人的同伴共用的工程簿。设计和已经对过现场的批次随世界保存。
 * 认领只属于当前世界会话，退出到标题时释放。重进后先核对中断批次再动手。
 */
final class ProjectBook extends SavedData {
    static final int BATCH = 32;
    static final int MAX_CELLS = 4096;
    private static final int TOTAL_CELLS = 16384;
    private static final int MAX_PROJECTS = 32;
    private static final int MAX_ROUTES = 64;
    private static final int FORMAT = 1;
    private final Map<Key, Project> projects = new LinkedHashMap<>();
    private final Map<Key, Route> routes = new LinkedHashMap<>();
    private boolean unreadable;

    record Key(String dimension, String name) {}
    record Route(String item, BlockPos pos, String container, int keep) {}
    enum Kind { BUILD, DIG }

    static ProjectBook forOwner(NumenPlayer her) {
        var server = her.getServer();
        if (her.getOwnerUuid() == null || server == null) throw failure("No world or owner for this project.");
        String name = "numen_projects_" + her.getOwnerUuid();
        var file = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(name + ".dat");
        ProjectBook result = SavedDataAccess.getOrCreate(server.overworld().getDataStorage(), name, file,
                ProjectBook::load, ProjectBook::new, ProjectBook::broken);
        result.check();
        return result;
    }

    static final class Project {
        final Key key;
        final Kind kind;
        final List<Design.Cell> cells;
        private final BitSet done = new BitSet();
        private final Map<UUID, Integer> claims = new LinkedHashMap<>();

        Project(Key key, Kind kind, List<Design.Cell> cells) {
            this.key = key;
            this.kind = kind;
            this.cells = List.copyOf(cells);
        }

        int count() { return (cells.size() + BATCH - 1) / BATCH; }
        int completed() {
            int full = done.cardinality() * BATCH;
            return done.get(count() - 1) ? full - (count() * BATCH - cells.size()) : full;
        }
        boolean complete() { return done.cardinality() == count(); }
        int workers() { return claims.size(); }
        int mine(UUID worker) { return claims.getOrDefault(worker, -1); }
        boolean release(UUID worker) { return claims.remove(worker) != null; }

        List<Design.Cell> batch(int index) {
            return cells.subList(index * BATCH, Math.min((index + 1) * BATCH, cells.size()));
        }

        // 一个同伴一次只持有一个批次。并行调用不会把同一批分给两个同伴。
        int reserve(UUID worker) {
            if (mine(worker) >= 0) return mine(worker);
            for (int i = done.nextClearBit(0); i < count(); i = done.nextClearBit(i + 1)) {
                if (!claims.containsValue(i)) {
                    claims.put(worker, i);
                    return i;
                }
            }
            return -1;
        }
    }

    Project create(Key key, Kind kind, List<Design.Cell> cells) {
        check();
        if (!validKey(key) || cells.isEmpty() || cells.size() > MAX_CELLS) {
            throw invalid("Use a name of 1 to 48 characters and 1 to 4096 blocks.");
        }
        if (projects.containsKey(key)) throw invalid("That project already exists. Resume it by its exact name.");
        if (projects.size() >= MAX_PROJECTS || projects.values().stream().mapToInt(p -> p.cells.size()).sum()
                + cells.size() > TOTAL_CELLS) {
            throw failure("Project book full. Ask before archiving a finished project.");
        }
        var seen = new HashSet<BlockPos>();
        for (var cell : cells) {
            if (!validPos(cell.pos()) || !seen.add(cell.pos()) || !validText(cell.block(), 256)) {
                throw invalid("Each cell needs a distinct valid location and a block name of up to 256 characters.");
            }
        }
        Project project = new Project(key, kind, cells);
        projects.put(key, project);
        setDirty();
        return project;
    }

    Project project(Key key) {
        check();
        Project p = projects.get(key);
        if (p == null) throw new ApiError(ErrorKind.NOT_FOUND, "No such project in this dimension.", "minecraft.projects()");
        return p;
    }

    List<Project> list(String dimension) {
        check();
        return projects.values().stream().filter(p -> p.key.dimension().equals(dimension)).toList();
    }

    // 只有服务端复查过的一整批才计入进度。脚本无法传入数字或完成标记。
    boolean confirm(Project p, UUID worker, Predicate<List<Design.Cell>> verified) {
        check();
        int index = p.mine(worker);
        if (projects.get(p.key) != p || index < 0) throw failure("No batch reserved by you in this project.");
        if (!verified.test(p.batch(index))) return false;
        p.done.set(index);
        p.release(worker);
        setDirty();
        return true;
    }

    void archive(Key key) {
        Project p = project(key);
        if (p.workers() > 0) throw failure("Release all active batches first.");
        projects.remove(key);
        setDirty();
    }

    void route(String dimension, Route route) {
        check();
        var key = new Key(dimension, route.item());
        if (!validId(dimension) || !validId(route.item()) || !validId(route.container()) || !validPos(route.pos())
                || route.keep() < 0 || route.keep() > 256) throw invalid("Invalid stock rule. Keep 0 to 256.");
        if (!routes.containsKey(key) && routes.size() >= MAX_ROUTES) throw failure("Stock rule limit reached (64).");
        routes.put(key, route);
        setDirty();
    }

    List<Route> routes(String dimension) {
        check();
        return routes.entrySet().stream().filter(e -> e.getKey().dimension().equals(dimension))
                .map(Map.Entry::getValue).toList();
    }

    boolean unroute(String dimension, String item) {
        check();
        if (routes.remove(new Key(dimension, item)) == null) return false;
        setDirty();
        return true;
    }

    static boolean validPos(BlockPos pos) { return BlockPos.of(pos.asLong()).equals(pos); }
    static boolean validText(String s, int max) {
        return s != null && !s.isBlank() && s.length() <= max && s.equals(s.strip())
                && s.chars().noneMatch(Character::isISOControl);
    }
    private static boolean validKey(Key key) {
        return validId(key.dimension()) && validText(key.name(), 48);
    }
    static boolean validId(String s) {
        return validText(s, 256) && s.indexOf(':') > 0 && !s.endsWith(":") && ResourceLocation.tryParse(s) != null;
    }

    @Override public CompoundTag save(CompoundTag root) {
        check();
        root.putInt("version", FORMAT);
        ListTag jobs = new ListTag();
        for (Project p : projects.values()) {
            CompoundTag tag = new CompoundTag();
            tag.putString("dimension", p.key.dimension());
            tag.putString("name", p.key.name());
            tag.putString("kind", p.kind.name());
            tag.putLongArray("done", p.done.toLongArray());
            ListTag cells = new ListTag();
            for (Design.Cell cell : p.cells) {
                CompoundTag entry = new CompoundTag();
                entry.putLong("pos", cell.pos().asLong());
                entry.putString("block", cell.block());
                cells.add(entry);
            }
            tag.put("cells", cells);
            jobs.add(tag);
        }
        root.put("projects", jobs);
        ListTag stock = new ListTag();
        routes.forEach((key, route) -> {
            CompoundTag tag = new CompoundTag();
            tag.putString("dimension", key.dimension());
            tag.putString("item", route.item());
            tag.putString("container", route.container());
            tag.putLong("pos", route.pos().asLong());
            tag.putInt("keep", route.keep());
            stock.add(tag);
        });
        root.put("stock", stock);
        return root;
    }

    static ProjectBook load(CompoundTag root) {
        ProjectBook result = new ProjectBook();
        try {
            if (!root.contains("version", Tag.TAG_INT) || root.getInt("version") != FORMAT) return broken();
            for (Tag raw : list(root, "projects", MAX_PROJECTS)) {
                CompoundTag tag = (CompoundTag) raw;
                Key key = new Key(tag.getString("dimension"), tag.getString("name"));
                List<Design.Cell> cells = new ArrayList<>();
                for (Tag entry : list(tag, "cells", MAX_CELLS)) {
                    CompoundTag cell = (CompoundTag) entry;
                    cells.add(new Design.Cell(pos(cell), cell.getString("block")));
                }
                Project p = result.create(key, Kind.valueOf(tag.getString("kind")), cells);
                if (!tag.contains("done", Tag.TAG_LONG_ARRAY)) return broken();
                long[] bits = tag.getLongArray("done");
                if (bits.length > (p.count() + 63) / 64) return broken();
                p.done.or(BitSet.valueOf(bits));
                if (p.done.length() > p.count()) return broken();
            }
            for (Tag raw : list(root, "stock", MAX_ROUTES)) {
                CompoundTag tag = (CompoundTag) raw;
                String dimension = tag.getString("dimension");
                String item = tag.getString("item");
                if (!tag.contains("keep", Tag.TAG_INT) || result.routes.containsKey(new Key(dimension, item))) return broken();
                result.route(dimension, new Route(item, pos(tag), tag.getString("container"), tag.getInt("keep")));
            }
            result.setDirty(false);
            return result;
        } catch (IllegalArgumentException | ApiError corrupt) {
            return broken();
        }
    }

    static ListTag list(CompoundTag tag, String field, int max) {
        if (!(tag.get(field) instanceof ListTag entries) || entries.size() > max
                || (!entries.isEmpty() && entries.getElementType() != Tag.TAG_COMPOUND)) {
            throw new IllegalArgumentException(field);
        }
        return entries;
    }

    static BlockPos pos(CompoundTag tag) {
        if (!tag.contains("pos", Tag.TAG_LONG)) throw new IllegalArgumentException("pos");
        return BlockPos.of(tag.getLong("pos"));
    }

    private static ProjectBook broken() {
        ProjectBook result = new ProjectBook();
        result.unreadable = true;
        return result;
    }
    private void check() {
        if (unreadable) throw failure("Project data unreadable. No writes. Check the world backup before reopening.");
    }
    static ApiError failure(String message) { return new ApiError(ErrorKind.FAILED, message, null); }
    static ApiError invalid(String message) { return new ApiError(ErrorKind.BAD_ARGUMENT, message, null); }
}
