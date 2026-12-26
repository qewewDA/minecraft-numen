package com.dwinovo.numen.plugins.minecraft.place;

import com.dwinovo.numen.api.sdk.ApiRegistry;
import com.dwinovo.numen.plugins.minecraft.NumenApiFixture;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class WorkBlockMemoryTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final String WORLD_A = "11111111-1111-1111-1111-111111111111";
    private static final String WORLD_B = "22222222-2222-2222-2222-222222222222";
    private static final UUID HOST_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID OTHER_PLAYER_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID COMPANION_A = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    private static final UUID COMPANION_B = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
    private static final BlockPos POS = new BlockPos(-72, 64, 400);

    @BeforeAll
    static void boot() {
        NumenApiFixture.install();
    }

    @Test
    void placeActionsAreRegisteredInTheMinecraftNamespace() {
        for (String name : List.of("remember_place", "place", "places", "forget_place", "walk_to_place")) {
            assertNotNull(ApiRegistry.function("minecraft." + name), name);
        }
    }

    @Test
    void chineseNamesAndQuotedNamesKeepTheOwnersWording() {
        assertEquals(new PlaceCommands.Description("主屋", "家,矿石"), PlaceCommands.parse("主屋 家,矿石"));
        assertEquals(new PlaceCommands.Description("东 厢房", "工作台"), PlaceCommands.parse("「东 厢房」 工作台"));
        assertEquals(new PlaceCommands.Description("My Home", "iron,ore"), PlaceCommands.parse("\"My Home\" iron,ore"));
        assertTrue(PlaceCommands.parse("\"unfinished").name().isEmpty());
    }

    @Test
    void samePositionCanRepresentDifferentStationsInTwoDimensions() {
        var memory = new WorkBlockMemory();
        memory.record("minecraft:chest", POS, OVERWORLD);
        memory.record("minecraft:furnace", POS, NETHER);
        var restored = WorkBlockMemory.load(memory.save(new CompoundTag()));
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("chest", OVERWORLD, POS)),
                restored.visible(OVERWORLD, p -> "minecraft:chest"));
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("furnace", NETHER, POS)),
                restored.visible(NETHER, p -> null));
        assertTrue(restored.visible(OVERWORLD, p -> "minecraft:air").isEmpty());
        assertEquals(1, restored.visible(NETHER, p -> null).size());
        assertTrue(restored.visible(null, p -> "minecraft:chest").isEmpty());
    }

    @Test
    void importsOnlyTrackedStationsAndLeavesTheSourceUntouched(@TempDir Path dir) throws IOException {
        Path source = dir.resolve("blocks.json");
        Path marker = writeMarker(dir, WORLD_A);
        String rows = """
                [
                  {"type":"chest","x":1,"y":65,"z":3},
                  {"type":"stone","dimension":"minecraft:overworld","x":2,"y":65,"z":4},
                  {"type":"barrel","dimension":"not a world","x":3,"y":0,"z":0},
                  {"x":100},
                  {"type":"mod:minecraft/crafting_table","dimension":"minecraft:overworld","x":4,"y":65,"z":5}
                ]
                """;
        Files.writeString(source, rows, StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);
        byte[] markerBytes = Files.readAllBytes(marker);
        var memory = new WorkBlockMemory();
        List<String> logs = captureLogs(() -> memory.importLegacy(dir, WORLD_A));
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(markerBytes, Files.readAllBytes(marker));
        assertEquals(rows, Files.readString(source, StandardCharsets.UTF_8));
        assertTrue(memory.isDirty());
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("crafting_table", OVERWORLD, new BlockPos(4,65,5))),
                memory.visible(OVERWORLD, p -> null));
        assertEquals(2, memory.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).size());
        memory.record("chest", new BlockPos(1,65,3), NETHER);
        assertEquals(1, memory.visible(NETHER, p -> null).size());
        assertEquals(2, memory.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).size());
        assertFalse(logs.isEmpty());
        assertNoSensitiveLeak(logs, dir, WORLD_A, null, "not a world");
    }

    @Test
    void evictionPreservesRecentlyUsedStations() {
        var memory = new WorkBlockMemory();
        for (int i = 0; i < 16; i++) memory.record("chest", POS.above(i), OVERWORLD);
        memory.record("chest", POS, OVERWORLD);
        memory.record("barrel", POS.below(), OVERWORLD);
        var saved = memory.visible(OVERWORLD, p -> null);
        assertEquals(16, saved.size());
        assertTrue(saved.stream().anyMatch(block -> block.pos().equals(POS)));
        assertTrue(saved.stream().noneMatch(block -> block.pos().equals(POS.above())));
    }

    @Test
    void rejectsLegacyImportAcrossDifferentWorldsWithoutModifyingSource(@TempDir Path dir) throws IOException {
        Path marker = writeMarker(dir, WORLD_A + "\n");
        Path source = dir.resolve("blocks.json");
        String payload = "[{\"type\":\"chest\",\"dimension\":\"minecraft:overworld\",\"x\":1,\"y\":65,\"z\":3,\"note\":\"secret_payload_token\"}]";
        Files.writeString(source, payload, StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);
        byte[] markerBytes = Files.readAllBytes(marker);

        var memory = new WorkBlockMemory();
        List<String> logs = captureLogs(() -> memory.importLegacy(dir, WORLD_B));

        assertTrue(memory.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(memory.isDirty());
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(markerBytes, Files.readAllBytes(marker));
        assertFalse(logs.isEmpty());
        assertNoSensitiveLeak(logs, dir, WORLD_A, null, "secret_payload_token");
        assertNoSensitiveLeak(logs, dir, WORLD_B, null, "secret_payload_token");
    }

    @Test
    void rejectsLegacyImportForWrongHostOrDedicatedServer(@TempDir Path root) throws IOException {
        assertTrue(WorkBlockMemory.shouldAttemptLegacyImport(HOST_ID, HOST_ID));
        assertFalse(WorkBlockMemory.shouldAttemptLegacyImport(null, HOST_ID));
        assertFalse(WorkBlockMemory.shouldAttemptLegacyImport(HOST_ID, null));
        assertFalse(WorkBlockMemory.shouldAttemptLegacyImport(HOST_ID, OTHER_PLAYER_ID));

        Path companionDir = Files.createDirectories(root.resolve(COMPANION_A.toString()));
        Path marker = writeMarker(companionDir, WORLD_A);
        Path source = companionDir.resolve("blocks.json");
        Files.writeString(source, "[{\"type\":\"chest\",\"dimension\":\"minecraft:overworld\",\"x\":1,\"y\":65,\"z\":3}]",
                StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);
        byte[] markerBytes = Files.readAllBytes(marker);

        var dedicated = new WorkBlockMemory();
        dedicated.importLegacyForHost(null, HOST_ID, COMPANION_A, companionDir, WORLD_A);
        assertTrue(dedicated.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(dedicated.isDirty());

        var wrongHost = new WorkBlockMemory();
        wrongHost.importLegacyForHost(HOST_ID, OTHER_PLAYER_ID, COMPANION_A, companionDir, WORLD_A);
        assertTrue(wrongHost.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(wrongHost.isDirty());

        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(markerBytes, Files.readAllBytes(marker));
    }

    @Test
    void rejectsLegacyImportForWrongCompanionDirectory(@TempDir Path root) throws IOException {
        Path companionDirA = Files.createDirectories(root.resolve(COMPANION_A.toString()));
        Path marker = writeMarker(companionDirA, WORLD_A);
        Path source = companionDirA.resolve("blocks.json");
        Files.writeString(source, "[{\"type\":\"furnace\",\"dimension\":\"minecraft:overworld\",\"x\":2,\"y\":65,\"z\":4}]",
                StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);
        byte[] markerBytes = Files.readAllBytes(marker);

        var memory = new WorkBlockMemory();
        List<String> logs = captureLogs(() -> memory.importLegacyForHost(HOST_ID, HOST_ID, COMPANION_B, companionDirA, WORLD_A));

        assertTrue(memory.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(memory.isDirty());
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(markerBytes, Files.readAllBytes(marker));
        assertFalse(logs.isEmpty());
        assertNoSensitiveLeak(logs, companionDirA, WORLD_A, COMPANION_A, "furnace");
        assertNoSensitiveLeak(logs, companionDirA, WORLD_A, COMPANION_B, "furnace");
    }

    @Test
    void rejectsLegacyImportWhenMarkerOrWorldIdIsMissingOrInvalid(@TempDir Path root) throws IOException {
        String validJson = "[{\"type\":\"chest\",\"dimension\":\"minecraft:overworld\",\"x\":1,\"y\":65,\"z\":3}]";

        // No blocks.json -> silent return.
        Path emptyDir = Files.createDirectories(root.resolve("empty"));
        var noFile = new WorkBlockMemory();
        List<String> silentLogs = captureLogs(() -> noFile.importLegacy(emptyDir, WORLD_A));
        assertTrue(silentLogs.isEmpty());
        assertFalse(noFile.isDirty());

        // Missing marker file.
        Path missingMarkerDir = Files.createDirectories(root.resolve("missing_marker"));
        Path missingMarkerFile = missingMarkerDir.resolve("blocks.json");
        Files.writeString(missingMarkerFile, validJson, StandardCharsets.UTF_8);
        byte[] missingBytes = Files.readAllBytes(missingMarkerFile);
        var missingMarkerMem = new WorkBlockMemory();
        List<String> missingLogs = captureLogs(() -> missingMarkerMem.importLegacy(missingMarkerDir, WORLD_A));
        assertTrue(missingMarkerMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(missingMarkerMem.isDirty());
        assertArrayEquals(missingBytes, Files.readAllBytes(missingMarkerFile));
        assertFalse(missingLogs.isEmpty());
        assertNoSensitiveLeak(missingLogs, missingMarkerDir, WORLD_A, null, "chest");

        // Blank marker file.
        Path blankMarkerDir = Files.createDirectories(root.resolve("blank_marker"));
        Path blankMarker = writeMarker(blankMarkerDir, "   \n\t ");
        Path blankMarkerFile = blankMarkerDir.resolve("blocks.json");
        Files.writeString(blankMarkerFile, validJson, StandardCharsets.UTF_8);
        byte[] blankMarkerBytes = Files.readAllBytes(blankMarker);
        byte[] blankFileBytes = Files.readAllBytes(blankMarkerFile);
        var blankMarkerMem = new WorkBlockMemory();
        List<String> blankLogs = captureLogs(() -> blankMarkerMem.importLegacy(blankMarkerDir, WORLD_A));
        assertTrue(blankMarkerMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(blankMarkerMem.isDirty());
        assertArrayEquals(blankMarkerBytes, Files.readAllBytes(blankMarker));
        assertArrayEquals(blankFileBytes, Files.readAllBytes(blankMarkerFile));
        assertFalse(blankLogs.isEmpty());
        assertNoSensitiveLeak(blankLogs, blankMarkerDir, WORLD_A, null, "chest");

        // Marker path is a directory.
        Path dirMarkerRoot = Files.createDirectories(root.resolve("dir_marker"));
        Files.createDirectories(dirMarkerRoot.resolve("world"));
        Path dirMarkerFile = dirMarkerRoot.resolve("blocks.json");
        Files.writeString(dirMarkerFile, validJson, StandardCharsets.UTF_8);
        byte[] dirMarkerFileBytes = Files.readAllBytes(dirMarkerFile);
        var dirMarkerMem = new WorkBlockMemory();
        List<String> dirMarkerLogs = captureLogs(() -> dirMarkerMem.importLegacy(dirMarkerRoot, WORLD_A));
        assertTrue(dirMarkerMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(dirMarkerMem.isDirty());
        assertArrayEquals(dirMarkerFileBytes, Files.readAllBytes(dirMarkerFile));
        assertFalse(dirMarkerLogs.isEmpty());
        assertNoSensitiveLeak(dirMarkerLogs, dirMarkerRoot, WORLD_A, null, "chest");

        // Current worldId null / empty / blank.
        Path validDir = Files.createDirectories(root.resolve("valid_marker"));
        writeMarker(validDir, WORLD_A);
        Path validFile = validDir.resolve("blocks.json");
        Files.writeString(validFile, validJson, StandardCharsets.UTF_8);
        byte[] validFileBytes = Files.readAllBytes(validFile);
        for (String badWorldId : new String[]{null, "", "   "}) {
            var badWorldMem = new WorkBlockMemory();
            List<String> badWorldLogs = captureLogs(() -> badWorldMem.importLegacy(validDir, badWorldId));
            assertTrue(badWorldMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
            assertFalse(badWorldMem.isDirty());
            assertArrayEquals(validFileBytes, Files.readAllBytes(validFile));
            assertFalse(badWorldLogs.isEmpty());
            assertNoSensitiveLeak(badWorldLogs, validDir, WORLD_A, null, "chest");
        }
    }

    @Test
    void handlesMalformedLegacyJsonAndAllBadEntriesWithoutMarkingDirty(@TempDir Path root) throws IOException {
        // Syntax error JSON.
        Path syntaxDir = Files.createDirectories(root.resolve("syntax"));
        writeMarker(syntaxDir, WORLD_A);
        Path syntaxFile = syntaxDir.resolve("blocks.json");
        String badSyntax = "[{broken_json_secret_token";
        Files.writeString(syntaxFile, badSyntax, StandardCharsets.UTF_8);
        byte[] syntaxBytes = Files.readAllBytes(syntaxFile);
        var syntaxMem = new WorkBlockMemory();
        List<String> syntaxLogs = captureLogs(() -> syntaxMem.importLegacy(syntaxDir, WORLD_A));
        assertTrue(syntaxMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(syntaxMem.isDirty());
        assertArrayEquals(syntaxBytes, Files.readAllBytes(syntaxFile));
        assertFalse(syntaxLogs.isEmpty());
        assertNoSensitiveLeak(syntaxLogs, syntaxDir, WORLD_A, null, "broken_json_secret_token");

        // Top-level object instead of array.
        Path objectDir = Files.createDirectories(root.resolve("object"));
        writeMarker(objectDir, WORLD_A);
        Path objectFile = objectDir.resolve("blocks.json");
        String objectJson = "{\"type\":\"chest\",\"secret\":\"top_level_object_token\"}";
        Files.writeString(objectFile, objectJson, StandardCharsets.UTF_8);
        byte[] objectBytes = Files.readAllBytes(objectFile);
        var objectMem = new WorkBlockMemory();
        List<String> objectLogs = captureLogs(() -> objectMem.importLegacy(objectDir, WORLD_A));
        assertTrue(objectMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(objectMem.isDirty());
        assertArrayEquals(objectBytes, Files.readAllBytes(objectFile));
        assertFalse(objectLogs.isEmpty());
        assertNoSensitiveLeak(objectLogs, objectDir, WORLD_A, null, "top_level_object_token");

        // All malformed entries -> not dirty.
        Path allBadDir = Files.createDirectories(root.resolve("all_bad"));
        writeMarker(allBadDir, WORLD_A);
        Path allBadFile = allBadDir.resolve("blocks.json");
        String allBadJson = """
                [
                  "not_an_object_secret",
                  {"type":"chest","x":1.5,"y":64,"z":2},
                  {"type":"chest","x":"1","y":64,"z":2},
                  {"type":123,"x":1,"y":64,"z":2},
                  {"type":"chest","dimension":999,"x":1,"y":64,"z":2},
                  {"type":"chest","dimension":"   ","x":1,"y":64,"z":2}
                ]
                """;
        Files.writeString(allBadFile, allBadJson, StandardCharsets.UTF_8);
        var allBadMem = new WorkBlockMemory();
        List<String> allBadLogs = captureLogs(() -> allBadMem.importLegacy(allBadDir, WORLD_A));
        assertTrue(allBadMem.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());
        assertFalse(allBadMem.isDirty());
        assertFalse(allBadLogs.isEmpty());
        assertNoSensitiveLeak(allBadLogs, allBadDir, WORLD_A, null, "not_an_object_secret");

        // Mixed valid and malformed entries -> keeps valid only and marks dirty.
        Path mixedDir = Files.createDirectories(root.resolve("mixed"));
        writeMarker(mixedDir, WORLD_A);
        Files.writeString(mixedDir.resolve("blocks.json"), """
                [
                  42,
                  {"type":"furnace","dimension":"minecraft:overworld","x":10,"y":64,"z":12},
                  {"type":"","x":1,"y":64,"z":2}
                ]
                """, StandardCharsets.UTF_8);
        var mixedMem = new WorkBlockMemory();
        List<String> mixedLogs = captureLogs(() -> mixedMem.importLegacy(mixedDir, WORLD_A));
        assertTrue(mixedMem.isDirty());
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("furnace", OVERWORLD, new BlockPos(10, 64, 12))),
                mixedMem.visible(OVERWORLD, p -> null));
        assertFalse(mixedLogs.isEmpty());
        assertNoSensitiveLeak(mixedLogs, mixedDir, WORLD_A, null, "furnace");
    }

    @Test
    void reimportingSameWorldIsIdempotentAndLeavesSourceUntouched(@TempDir Path dir) throws IOException {
        Path marker = writeMarker(dir, WORLD_A);
        Path source = dir.resolve("blocks.json");
        Files.writeString(source, "[{\"type\":\"barrel\",\"dimension\":\"minecraft:overworld\",\"x\":5,\"y\":65,\"z\":7}]",
                StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);
        byte[] markerBytes = Files.readAllBytes(marker);

        var memory = new WorkBlockMemory();
        memory.importLegacy(dir, WORLD_A);
        assertTrue(memory.isDirty());
        memory.setDirty(false);

        memory.importLegacy(dir, WORLD_A);
        assertFalse(memory.isDirty());
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("barrel", OVERWORLD, new BlockPos(5, 65, 7))),
                memory.visible(OVERWORLD, p -> null));
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(markerBytes, Files.readAllBytes(marker));
    }

    @Test
    void doesNotOverwriteOrEvictExistingRecordsOnLegacyImport(@TempDir Path dir) throws IOException {
        writeMarker(dir, WORLD_A);
        Path source = dir.resolve("blocks.json");
        Files.writeString(source, "[{\"type\":\"furnace\",\"dimension\":\"minecraft:overworld\",\"x\":99,\"y\":64,\"z\":99}]",
                StandardCharsets.UTF_8);
        byte[] sourceBytes = Files.readAllBytes(source);

        var single = new WorkBlockMemory();
        single.record("chest", POS, OVERWORLD);
        single.setDirty(false);
        single.importLegacy(dir, WORLD_A);
        assertFalse(single.isDirty());
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("chest", OVERWORLD, POS)),
                single.visible(OVERWORLD, p -> null));

        var full = new WorkBlockMemory();
        for (int i = 0; i < 16; i++) {
            full.record("chest", POS.above(i), OVERWORLD);
        }
        full.setDirty(false);
        full.importLegacy(dir, WORLD_A);
        assertFalse(full.isDirty());
        var stations = full.visible(OVERWORLD, p -> null);
        assertEquals(16, stations.size());
        assertTrue(stations.stream().anyMatch(b -> b.pos().equals(POS)));
        assertTrue(stations.stream().noneMatch(b -> b.pos().equals(new BlockPos(99, 64, 99))));
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
    }

    @Test
    void dimensionlessLegacyEntriesStayNullAcrossRoundTripAndClearWhenBound(@TempDir Path dir) throws IOException {
        writeMarker(dir, WORLD_A);
        Files.writeString(dir.resolve("blocks.json"), "[{\"type\":\"chest\",\"x\":1,\"y\":65,\"z\":3}]",
                StandardCharsets.UTF_8);

        // Cross-world import refuses dimensionless entries too.
        var rejected = new WorkBlockMemory();
        rejected.importLegacy(dir, WORLD_B);
        assertTrue(rejected.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND).isEmpty());

        // Same-world import preserves absent dimension across save/load.
        var accepted = new WorkBlockMemory();
        accepted.importLegacy(dir, WORLD_A);
        CompoundTag savedTag = accepted.save(new CompoundTag());
        ListTag savedList = savedTag.getList("blocks", Tag.TAG_COMPOUND);
        assertEquals(1, savedList.size());
        assertFalse(savedList.getCompound(0).contains("dimension"));

        var reloaded = WorkBlockMemory.load(savedTag);
        CompoundTag reloadedTag = reloaded.save(new CompoundTag());
        assertEquals(1, reloadedTag.getList("blocks", Tag.TAG_COMPOUND).size());
        assertFalse(reloadedTag.getList("blocks", Tag.TAG_COMPOUND).getCompound(0).contains("dimension"));

        // Recording the same position with a dimension removes the null-dimension entry.
        reloaded.record("chest", new BlockPos(1, 65, 3), NETHER);
        ListTag boundList = reloaded.save(new CompoundTag()).getList("blocks", Tag.TAG_COMPOUND);
        assertEquals(1, boundList.size());
        assertEquals(NETHER, boundList.getCompound(0).getString("dimension"));
    }

    @Test
    void unloadedChunkKeepsEntryCleanWhileLoadedMismatchRemovesOnlyThatDimension() {
        var memory = new WorkBlockMemory();
        memory.record("minecraft:chest", POS, OVERWORLD);
        memory.record("minecraft:chest", POS, NETHER);
        memory.setDirty(false);

        assertEquals(1, memory.visible(OVERWORLD, p -> null).size());
        assertFalse(memory.isDirty());

        assertTrue(memory.visible(OVERWORLD, p -> "minecraft:air").isEmpty());
        assertTrue(memory.isDirty());
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("chest", NETHER, POS)),
                memory.visible(NETHER, p -> null));
    }

    @Test
    void legacyImportCapsAtSixteenEntriesKeepingMostRecent(@TempDir Path dir) throws IOException {
        writeMarker(dir, WORLD_A);
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) json.append(',');
            json.append("{\"type\":\"chest\",\"dimension\":\"minecraft:overworld\",\"x\":")
                    .append(i).append(",\"y\":64,\"z\":0}");
        }
        json.append(']');
        Files.writeString(dir.resolve("blocks.json"), json.toString(), StandardCharsets.UTF_8);

        var memory = new WorkBlockMemory();
        memory.importLegacy(dir, WORLD_A);
        var stations = memory.visible(OVERWORLD, p -> null);
        assertEquals(16, stations.size());
        assertTrue(stations.stream().noneMatch(b -> b.pos().getX() < 4));
        assertTrue(stations.stream().anyMatch(b -> b.pos().getX() == 4));
        assertTrue(stations.stream().anyMatch(b -> b.pos().getX() == 19));
        assertTrue(memory.isDirty());
    }

    private static Path dataFile(Path dir) {
        return dir.resolve("numen_work_blocks_" + COMPANION_A + ".dat");
    }

    private static void assertLockedMemory(Path dir) throws IOException {
        byte[] before = Files.readAllBytes(dataFile(dir));
        var storage = new DimensionDataStorage(dir.toFile(), DataFixers.getDataFixer());
        var memory = WorkBlockMemory.getOrCreate(storage, dir, COMPANION_A, () -> fail("must not re-import"));
        memory.record("chest", POS, OVERWORLD);
        assertTrue(memory.visible(OVERWORLD, p -> fail("must not inspect the world")).isEmpty());
        assertFalse(memory.isDirty());
        assertThrows(IllegalStateException.class, () -> memory.save(new CompoundTag()));
        storage.save();
        assertArrayEquals(before, Files.readAllBytes(dataFile(dir)));
    }

    private static void writeSavedRoot(Path dir, CompoundTag root) throws IOException {
        root.putInt("DataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
        NbtIo.writeCompressed(root, dataFile(dir).toFile());
    }

    @Test
    void unreadableFileNeverTriggersLegacyImport(@TempDir Path dir) throws IOException {
        Files.write(dataFile(dir), new byte[] {1, 2, 3});
        assertLockedMemory(dir);
    }

    @Test
    void missingOrWrongOuterDataIsNotANewMemory(@TempDir Path dir) throws IOException {
        CompoundTag root = new CompoundTag();
        writeSavedRoot(dir, root);
        assertLockedMemory(dir);
        root.putString("data", "wrong type");
        writeSavedRoot(dir, root);
        assertLockedMemory(dir);
    }

    @Test
    void wrongBlocksTypeAndPartiallyCorruptListsStayUntouched(@TempDir Path dir) throws IOException {
        CompoundTag root = new CompoundTag();
        CompoundTag data = new CompoundTag();
        data.putString("blocks", "not a list");
        root.put("data", data);
        writeSavedRoot(dir, root);
        assertLockedMemory(dir);

        var source = new WorkBlockMemory();
        source.record("furnace", POS, OVERWORLD);
        source.record("chest", POS.above(), OVERWORLD);
        source.save(data);
        CompoundTag second = data.getList("blocks", Tag.TAG_COMPOUND).getCompound(1);
        second.putInt("dimension", 42);
        writeSavedRoot(dir, root);
        assertLockedMemory(dir);
        second.putString("dimension", OVERWORLD);
        second.remove("pos");
        writeSavedRoot(dir, root);
        assertLockedMemory(dir);
    }

    @Test
    void validEmptyCompoundCanRememberWithoutReimporting(@TempDir Path dir) throws IOException {
        CompoundTag root = new CompoundTag();
        root.put("data", new CompoundTag());
        writeSavedRoot(dir, root);
        var storage = new DimensionDataStorage(dir.toFile(), DataFixers.getDataFixer());
        var memory = WorkBlockMemory.getOrCreate(storage, dir, COMPANION_A, () -> fail("already exists"));
        memory.record("chest", POS, OVERWORLD);
        assertTrue(memory.isDirty());
        storage.save();
        var reloaded = WorkBlockMemory.getOrCreate(new DimensionDataStorage(dir.toFile(), DataFixers.getDataFixer()),
                dir, COMPANION_A, () -> fail("must load saved stations"));
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("chest", OVERWORLD, POS)),
                reloaded.visible(OVERWORLD, p -> null));
        assertFalse(reloaded.isDirty());
    }

    @Test
    void onlyNewMemoryRunsLegacyInitializer(@TempDir Path dir) {
        var storage = new DimensionDataStorage(dir.toFile(), DataFixers.getDataFixer());
        WorkBlockMemory.getOrCreate(storage, dir, COMPANION_A, () -> {
            var imported = new WorkBlockMemory();
            imported.record("furnace", POS, OVERWORLD);
            return imported;
        });
        var cached = WorkBlockMemory.getOrCreate(storage, dir, COMPANION_A, () -> fail("already initialized"));
        assertEquals(List.of(new WorkBlockMemory.KnownBlock("furnace", OVERWORLD, POS)),
                cached.visible(OVERWORLD, p -> null));
    }

    private static Path writeMarker(Path dir, String worldId) throws IOException {
        Path marker = dir.resolve("world");
        Files.writeString(marker, worldId, StandardCharsets.UTF_8);
        return marker;
    }

    private static List<String> captureLogs(Runnable action) {
        Logger logger = (Logger) LogManager.getLogger("NumenContent");
        List<String> messages = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("work-block-test-" + UUID.randomUUID(),
                null, null, false, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
        return messages;
    }

    private static void assertNoSensitiveLeak(List<String> logs, Path dir, String worldId, UUID companionId, String payload) {
        for (String line : logs) {
            assertFalse(line.contains(dir.toString()), () -> "log leaked directory path: " + line);
            if (worldId != null && !worldId.isBlank()) {
                assertFalse(line.contains(worldId), () -> "log leaked worldId: " + line);
            }
            if (companionId != null) {
                assertFalse(line.contains(companionId.toString()), () -> "log leaked companion UUID: " + line);
            }
            if (payload != null && !payload.isBlank()) {
                assertFalse(line.contains(payload), () -> "log leaked payload: " + line);
            }
        }
    }
}
