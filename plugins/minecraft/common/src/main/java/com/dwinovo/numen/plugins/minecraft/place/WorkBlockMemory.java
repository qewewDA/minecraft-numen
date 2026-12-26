package com.dwinovo.numen.plugins.minecraft.place;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.plugins.minecraft.Constants;
import com.dwinovo.numen.plugins.minecraft.NumenContent;
import com.dwinovo.numen.plugins.minecraft.SavedDataAccess;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** 每只同伴一份工作方块记忆，随存档保存。交互和状态查询都在服务端主线程。 */
public final class WorkBlockMemory extends SavedData {
    private static final int MAX_ENTRIES = 16;
    private static final Set<String> TYPES = Set.of(
            "crafting_table", "furnace", "blast_furnace", "smoker",
            "chest", "barrel", "ender_chest", "anvil", "chipped_anvil", "damaged_anvil",
            "grindstone", "stonecutter", "smithing_table", "enchanting_table", "brewing_stand", "lodestone");

    private record Key(String dimension, long pos) {}
    private final LinkedHashMap<Key, String> blocks = new LinkedHashMap<>();
    private boolean unreadable;

    public record KnownBlock(@Doc("The station type.") String type,
                             @Doc("The dimension at the time of use.") String dimension,
                             @Doc("Its exact cell.") BlockPos pos) {}

    public record KnownStations(@Doc("Stations you used in this dimension. Reuse them instead of placing duplicates.")
                                List<KnownBlock> knownBlocks) {}

    private static WorkBlockMemory memory(NumenPlayer her) {
        var server = her.getServer();
        UUID companionId = her.getUUID();
        Path dataDir = server.getWorldPath(LevelResource.ROOT).resolve("data");
        return getOrCreate(server.overworld().getDataStorage(), dataDir, companionId, () -> {
            var memory = new WorkBlockMemory();
            var host = server.getSingleplayerProfile();
            // 专用服务器和局域网访客没有访问房主客户端旧文件的权限。
            UUID hostId = host == null ? null : host.getId();
            UUID verifiedOwnerId = hostId != null && her.isOwnedByPlayer(hostId) ? hostId : null;
            if (shouldAttemptLegacyImport(hostId, verifiedOwnerId)) {
                var worldId = NumenContent.api().worldId(server);
                if (worldId.isEmpty()) {
                    Constants.LOG.warn("[numen-work-blocks] skipped legacy import: missing world id");
                } else {
                    memory.importLegacyForHost(hostId, verifiedOwnerId, companionId,
                            NumenContent.api().configDir().resolve("companions").resolve(companionId.toString()),
                            worldId.get());
                }
            }
            return memory;
        });
    }

    static WorkBlockMemory getOrCreate(DimensionDataStorage storage, Path dataDir, UUID companionId,
                                       Supplier<WorkBlockMemory> create) {
        String name = "numen_work_blocks_" + companionId;
        return SavedDataAccess.getOrCreate(storage, name, dataDir.resolve(name + ".dat"),
                WorkBlockMemory::load, create, WorkBlockMemory::unreadableMemory);
    }

    private static WorkBlockMemory unreadableMemory() {
        Constants.LOG.warn("[numen-work-blocks] Cannot read saved stations; memory disabled for this session");
        WorkBlockMemory broken = new WorkBlockMemory();
        broken.unreadable = true;
        return broken;
    }

    static boolean shouldAttemptLegacyImport(UUID hostId, UUID ownerId) {
        return hostId != null && hostId.equals(ownerId);
    }

    void importLegacyForHost(UUID hostId, UUID ownerId, UUID companionId, Path companionDir, String expectedWorldId) {
        if (!shouldAttemptLegacyImport(hostId, ownerId)) {
            return;
        }
        if (companionId == null || companionDir == null) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: invalid companion directory");
            return;
        }
        Path fileName = companionDir.getFileName();
        if (fileName == null || !companionId.toString().equals(fileName.toString())) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: companion mismatch");
            return;
        }
        importLegacy(companionDir, expectedWorldId);
    }

    /** 只记原版确实接下的交互，维度来自按下右键的时刻。 */
    public static void used(NumenPlayer her, String dimension, BlockPos pos, String blockId) {
        if (TYPES.contains(stationType(blockId))) memory(her).record(blockId, pos, dimension);
    }

    /** 答复只属于同伴本人。未加载的区块不读取、不加载，也不当作工作方块已消失。 */
    public static KnownStations describe(NumenPlayer her, Entity entity) {
        if (entity != her) return null;
        var level = her.level();
        var stations = memory(her).visible(level.dimension().location().toString(),
                pos -> level.hasChunkAt(pos) ? PlaceBook.blockIdAt(level, pos) : null);
        return stations.isEmpty() ? null : new KnownStations(stations);
    }

    static String stationType(String id) {
        return id.substring(Math.max(id.lastIndexOf('/'), id.indexOf(':')) + 1);
    }

    void record(String blockId, BlockPos pos, String dimension) {
        // 记忆损坏不能影响已经成功的交互，也不能产生会覆盖原件的脏数据。
        if (!unreadable && putBlock(blockId, pos, dimension)) {
            setDirty();
        }
    }

    private boolean putBlock(String blockId, BlockPos pos, String dimension) {
        if (blockId == null) return false;
        String type = stationType(blockId);
        if (!TYPES.contains(type)) return false;
        if (dimension != null) {
            ResourceLocation id = ResourceLocation.tryParse(dimension);
            if (id == null || dimension.isBlank()) return false;
            dimension = id.toString();
            blocks.remove(new Key(null, pos.asLong()));
        }
        Key key = new Key(dimension, pos.asLong());
        blocks.remove(key);
        blocks.put(key, type);
        while (blocks.size() > MAX_ENTRIES) blocks.remove(blocks.keySet().iterator().next());
        return true;
    }

    List<KnownBlock> visible(String here, Function<BlockPos, String> loadedBlockId) {
        if (unreadable || here == null) return List.of();
        Iterator<Map.Entry<Key, String>> entries = blocks.entrySet().iterator();
        while (entries.hasNext()) {
            var e = entries.next();
            if (!here.equals(e.getKey().dimension())) continue;
            String actual = loadedBlockId.apply(BlockPos.of(e.getKey().pos()));
            if (actual != null && !stationType(actual).equals(e.getValue())) {
                entries.remove();
                setDirty();
            }
        }
        return blocks.entrySet().stream().filter(e -> here.equals(e.getKey().dimension()))
                .map(e -> new KnownBlock(e.getValue(), here, BlockPos.of(e.getKey().pos()))).toList();
    }

    /** 只在新数据为空、当前世界身份与同伴目录下的 {@code world} 标记一致时只读导入。没有维度的旧条目先保留，到下次实际使用时再确定。 */
    void importLegacy(Path companionDir, String expectedWorldId) {
        if (unreadable || !blocks.isEmpty()) return;
        if (companionDir == null || expectedWorldId == null || expectedWorldId.isBlank()) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: missing world id");
            return;
        }
        Path marker = companionDir.resolve("world");
        Path file = companionDir.resolve("blocks.json");
        if (!Files.isRegularFile(file)) return;
        if (!Files.isRegularFile(marker)) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: missing world marker");
            return;
        }
        String markedWorld;
        try {
            markedWorld = Files.readString(marker, StandardCharsets.UTF_8).strip();
        } catch (IOException ex) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: cannot read world marker");
            return;
        }
        if (markedWorld.isEmpty() || !markedWorld.equals(expectedWorldId)) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: world marker mismatch");
            return;
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: cannot read legacy records");
            return;
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (RuntimeException ex) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: invalid legacy json");
            return;
        }
        if (!parsed.isJsonArray()) {
            Constants.LOG.warn("[numen-work-blocks] skipped legacy import: legacy payload is not an array");
            return;
        }
        int imported = 0;
        int damaged = 0;
        for (JsonElement element : parsed.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                damaged++;
                continue;
            }
            JsonObject o = element.getAsJsonObject();
            String dimension = null;
            if (o.has("dimension") && !o.get("dimension").isJsonNull()) {
                JsonElement dimEl = o.get("dimension");
                if (!dimEl.isJsonPrimitive() || !dimEl.getAsJsonPrimitive().isString()) {
                    damaged++;
                    continue;
                }
                dimension = dimEl.getAsString();
                if (dimension.isBlank() || ResourceLocation.tryParse(dimension) == null) {
                    damaged++;
                    continue;
                }
            }
            Integer x = tryGetInt(o, "x");
            Integer y = tryGetInt(o, "y");
            Integer z = tryGetInt(o, "z");
            String type = tryGetString(o, "type");
            if (x == null || y == null || z == null || type == null || type.isBlank()) {
                damaged++;
                continue;
            }
            if (putBlock(type, new BlockPos(x, y, z), dimension)) {
                imported++;
            }
        }
        if (imported > 0) {
            setDirty();
        }
        if (damaged > 0) {
            Constants.LOG.warn("[numen-work-blocks] skipped {} malformed legacy work block records", damaged);
        }
    }

    private static Integer tryGetInt(JsonObject o, String key) {
        if (!o.has(key)) return null;
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return null;
        try {
            return el.getAsJsonPrimitive().getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            return null;
        }
    }

    private static String tryGetString(JsonObject o, String key) {
        if (!o.has(key)) return null;
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return null;
        return el.getAsString();
    }

    static WorkBlockMemory load(CompoundTag tag) {
        var memory = new WorkBlockMemory();
        if (tag.isEmpty()) return memory;
        if (!(tag.get("blocks") instanceof ListTag rows) || rows.size() > MAX_ENTRIES) {
            return unreadableMemory();
        }
        for (Tag item : rows) {
            if (!(item instanceof CompoundTag row)
                    || !row.contains("pos", Tag.TAG_LONG)
                    || !row.contains("type", Tag.TAG_STRING)
                    || (row.contains("dimension") && !row.contains("dimension", Tag.TAG_STRING))) {
                return unreadableMemory();
            }
            String dimension = row.contains("dimension") ? row.getString("dimension") : null;
            if (!memory.putBlock(row.getString("type"), BlockPos.of(row.getLong("pos")), dimension)) {
                return unreadableMemory();
            }
        }
        // 读盘时不允许静默合并重复记录，或把一个损坏列表保存成部分结果。
        return memory.blocks.size() == rows.size() ? memory : unreadableMemory();
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        if (unreadable) throw new IllegalStateException("Invalid saved work block memory");
        ListTag rows = new ListTag();
        blocks.forEach((key, type) -> {
            CompoundTag row = new CompoundTag();
            row.putLong("pos", key.pos());
            if (key.dimension() != null) row.putString("dimension", key.dimension());
            row.putString("type", type);
            rows.add(row);
        });
        tag.put("blocks", rows);
        return tag;
    }
}
