package com.dwinovo.numen.plugins.minecraft.partner;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.plugins.minecraft.SavedDataAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;

import java.util.*;

/** Persistent facts only. Never persist permission to move, execute a lesson, or watch the player. */
final class Daybook extends SavedData {
    record Entry(int id, long day, String type, String detail, String dim, BlockPos at) {}
    record Mark(String dim, BlockPos pos) {}
    record Cell(BlockPos pos, String block) {}
    record Lesson(String type, String dim, List<Cell> cells) {
        Lesson {
            cells = List.copyOf(cells);
            if (!Set.of("build","farm","sort","craft").contains(type) || cells.isEmpty() || cells.size() > 16
                    || (type.equals("sort") || type.equals("craft")) && cells.size()!=1
                    || cells.stream().map(Cell::pos).distinct().count() != cells.size())
                throw new IllegalArgumentException();
            for (var c : cells) {
                if (!c.block.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || c.block.length()>128) throw new IllegalArgumentException();
            }
        }
    }
    private boolean broken;
    boolean readable() { return !broken; }
    private int serial;
    final List<Entry> history = new ArrayList<>();
    final Map<String,Mark> marks = new LinkedHashMap<>();
    final Map<String,Lesson> lessons = new LinkedHashMap<>();
    final Map<String,Integer> practice = new LinkedHashMap<>();
    String dream = "";
    String wish = "";
    int volume = 1;

    static Daybook of(NumenPlayer worker) {
        var server = Objects.requireNonNull(worker.getServer());
        String key = "numen_pal_" + worker.getOwnerUuid() + "_" + worker.getUUID();
        var file = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(key + ".dat");
        var book = SavedDataAccess.getOrCreate(server.overworld().getDataStorage(), key, file,
                Daybook::read, Daybook::new, Daybook::bad);
        if (book.broken) throw new IllegalStateException("Cannot read companion journal. Preserve the original data file.");
        return book;
    }

    static boolean name(String text) {
        return text != null && text.matches("[\\p{L}\\p{N}_-]{1,24}");
    }
    static boolean text(String s) {
        return s != null && !s.isBlank() && s.length() <= 96 && s.indexOf(0xa7) < 0
                && s.codePoints().noneMatch(Character::isISOControl);
    }
    void record(long day, String type, String detail, String dim, BlockPos pos) {
        if (!text(detail) || serial==Integer.MAX_VALUE) throw new IllegalArgumentException();
        if (history.size() >= 120) history.remove(0);
        history.add(new Entry(++serial,day,type,detail,dim,pos.immutable()));
        setDirty();
    }
    void learn(String title, Lesson lesson) {
        if (!name(title) || lessons.size() >= 16 || lessons.containsKey(title)) throw new IllegalArgumentException();
        lessons.put(title,lesson);
        setDirty();
    }
    void mark(String title, String dim, BlockPos pos) {
        if (!name(title) || !marks.containsKey(title) && marks.size() >= 48) throw new IllegalArgumentException();
        marks.put(title,new Mark(dim,pos.immutable()));
        setDirty();
    }
    void practice(String type) {
        if (practice.size() < 24 || practice.containsKey(type))
            practice.compute(type,(k,n)-> n==null ? 1 : Math.min(99,n+1));
        setDirty();
    }
    @Override public CompoundTag save(CompoundTag root) {
        if (broken) throw new IllegalStateException("Unreadable field journal");
        root.putInt("version",1);
        root.putInt("serial",serial);
        root.putInt("volume",volume);
        root.putString("goal",dream);
        root.putString("wish",wish);
        var events = new ListTag();
        for (var e:history) {
            var t = new CompoundTag();
            t.putInt("id",e.id); t.putLong("day",e.day); t.putString("type",e.type);
            t.putString("detail",e.detail); t.putString("dim",e.dim); t.putLong("at",e.at.asLong());
            events.add(t);
        }
        root.put("diary",events);
        var places = new ListTag();
        marks.forEach((n,m)->{
            var t = new CompoundTag();
            t.putString("name",n); t.putString("dim",m.dim); t.putLong("at",m.pos.asLong()); places.add(t);
        });
        root.put("marks",places);
        var skills = new ListTag();
        lessons.forEach((n,l)->{
            var t = new CompoundTag();
            t.putString("name",n); t.putString("type",l.type); t.putString("dim",l.dim);
            var cells = new ListTag();
            for (var cell:l.cells) {
                var x = new CompoundTag();
                x.putLong("at",cell.pos.asLong()); x.putString("block",cell.block); cells.add(x);
            }
            t.put("cells",cells); skills.add(t);
        });
        root.put("lessons",skills);
        var freq = new CompoundTag();
        practice.forEach(freq::putInt);
        root.put("practice",freq);
        return root;
    }

    private static Daybook bad() {
        Daybook b = new Daybook();
        b.broken = true;
        return b;
    }

    private static ListTag list(CompoundTag root, String key, int max) {
        if (!(root.get(key) instanceof ListTag l) || l.size()>max || (!l.isEmpty() && l.getElementType()!=Tag.TAG_COMPOUND))
            throw new IllegalArgumentException();
        return l;
    }
    private static BlockPos at(CompoundTag t) {
        if (!t.contains("at",Tag.TAG_LONG)) throw new IllegalArgumentException();
        return BlockPos.of(t.getLong("at"));
    }

    static Daybook read(CompoundTag root) {
        Daybook b = new Daybook();
        try {
            if (root.getInt("version")!=1 || !root.contains("practice",Tag.TAG_COMPOUND)) return bad();
            b.serial=root.getInt("serial");
            b.volume=root.getInt("volume");
            b.dream=root.getString("goal");
            b.wish=root.getString("wish");
            if (b.volume<0 || b.volume>2 || b.serial<0 || !b.dream.isEmpty() && !text(b.dream)
                    || !b.wish.isEmpty() && !text(b.wish)) return bad();
            int prev=0;
            for (var raw:list(root,"diary",120)) {
                var t=(CompoundTag)raw;
                var e=new Entry(t.getInt("id"),t.getLong("day"),t.getString("type"),t.getString("detail"),t.getString("dim"),at(t));
                if (e.id<=prev || e.id>b.serial || !name(e.type) || !text(e.detail) || e.dim.isBlank()) return bad();
                b.history.add(e); prev=e.id;
            }
            for (var raw:list(root,"marks",48)) {
                var t=(CompoundTag)raw;
                var key=t.getString("name");
                if (b.marks.containsKey(key) || t.getString("dim").isBlank()) return bad();
                b.mark(key,t.getString("dim"),at(t));
            }
            for (var raw:list(root,"lessons",16)) {
                var t=(CompoundTag)raw;
                var cells = new ArrayList<Cell>();
                for (var value:list(t,"cells",16)) {
                    var x=(CompoundTag)value;
                    cells.add(new Cell(at(x),x.getString("block")));
                }
                if (t.getString("dim").isBlank()) return bad();
                b.learn(t.getString("name"),new Lesson(t.getString("type"),t.getString("dim"),cells));
            }
            var freq=root.getCompound("practice");
            if (freq.size()>24) return bad();
            for (String k:freq.getAllKeys()) {
                int n=freq.getInt(k);
                if (!name(k) || n<1 || n>99) return bad();
                b.practice.put(k,n);
            }
        } catch (IllegalArgumentException corrupt) { return bad(); }
        b.setDirty(false);
        return b;
    }
}
