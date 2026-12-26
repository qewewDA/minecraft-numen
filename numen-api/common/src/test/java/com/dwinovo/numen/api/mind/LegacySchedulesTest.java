package com.dwinovo.numen.api.mind;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacySchedulesTest {

    @TempDir
    Path dir;

    @Test
    void handedOverReplacesExistingTargetFile() throws IOException {
        Path source = dir.resolve(LegacySchedules.FILE);
        Path target = dir.resolve("schedules.handed-over.json");
        Files.writeString(source, "{\"schedules\":[{\"id\":\"new\"}]}", StandardCharsets.UTF_8);
        Files.writeString(target, "{\"schedules\":[{\"id\":\"old\"}]}", StandardCharsets.UTF_8);

        LegacySchedules.handedOver(source);

        assertFalse(Files.exists(source));
        assertTrue(Files.isRegularFile(target));
        assertEquals("{\"schedules\":[{\"id\":\"new\"}]}", Files.readString(target, StandardCharsets.UTF_8));
    }
}
