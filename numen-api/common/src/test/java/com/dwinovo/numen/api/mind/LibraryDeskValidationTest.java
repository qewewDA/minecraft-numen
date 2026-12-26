package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.keys.Keychain;
import com.dwinovo.numen.api.keys.Keys;
import com.dwinovo.numen.api.library.Library;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.LibraryKind;
import com.dwinovo.numen.api.library.Shipped;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.mcp.server.McpMode;
import com.dwinovo.numen.api.store.Io;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class LibraryDeskValidationTest {

    private static final UUID OWNER = UUID.randomUUID();

    @TempDir
    Path dir;

    private ClientPrefs prefs;
    private McpMode mcpMode;
    private LibraryDesk desk;

    @BeforeEach
    void setUp() {
        Io io = Io.direct(e -> {
            throw e;
        });
        LibraryHub hub = LibraryHub.local(new Home(dir.resolve("library"), io), Switches.inMemory(), List.of(), Set.of());
        ProviderLibrary providers = new ProviderLibrary(hub.library(ProviderLibrary.KIND),
                new Keys(new Keychain(new Home(dir.resolve("keys"), io))),
                new ModelCatalog(() -> ""));
        prefs = new ClientPrefs(new Home(dir.resolve("prefs"), io));
        ConsentVenues venues = new ConsentVenues((c, id, d, note) -> { });
        mcpMode = new McpMode(new Home(dir.resolve("mcp"), io), OWNER, null, venues, "test");
        desk = new LibraryDesk(new LibraryDesk.Sources() {
            @Override
            public Library library(LibraryKind kind) {
                return hub.library(kind);
            }

            @Override
            public ProviderLibrary providers() {
                return providers;
            }

            @Override
            public ClientPrefs prefs() {
                return prefs;
            }

            @Override
            public List<LoopHost> brains() {
                return List.of();
            }

            @Override
            public Shipped.Manifest manifest() {
                return hub.manifest();
            }

            @Override
            public Keychain keys() {
                return null;
            }

            @Override
            public ClientMcp mcp() {
                return null;
            }

            @Override
            public McpMode external() {
                return mcpMode;
            }
        }, providers.catalog());
    }

    @Test
    void prefsRejectsMalformedInitiativeTypes() {
        int before = prefs.initiative();

        JsonObject stringVal = new JsonObject();
        stringVal.addProperty("initiative", "high");
        assertNotNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, stringVal).problem());

        JsonObject boolVal = new JsonObject();
        boolVal.addProperty("initiative", true);
        assertNotNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, boolVal).problem());

        JsonObject floatVal = new JsonObject();
        floatVal.addProperty("initiative", 1.5);
        assertNotNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, floatVal).problem());

        JsonObject objectVal = new JsonObject();
        objectVal.add("initiative", new JsonObject());
        assertNotNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, objectVal).problem());

        JsonObject nullVal = new JsonObject();
        nullVal.add("initiative", JsonNull.INSTANCE);
        assertNotNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, nullVal).problem());

        assertEquals(before, prefs.initiative());

        JsonObject valid = new JsonObject();
        valid.addProperty("initiative", 4);
        assertNull(desk.handle(OWNER, LibraryDesk.PREFS, LibraryDesk.PUT, valid).problem());
        assertEquals(4, prefs.initiative());
    }

    @Test
    void mcpServerRejectsMalformedFieldsWithoutThrowing() {
        JsonObject badHost = new JsonObject();
        badHost.addProperty("host", 123);
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badHost).problem());

        JsonObject badPort = new JsonObject();
        badPort.addProperty("port", "not-a-port");
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badPort).problem());

        JsonObject badTimeout = new JsonObject();
        badTimeout.add("callTimeoutSeconds", new JsonArray());
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badTimeout).problem());

        JsonObject badHiddenType = new JsonObject();
        badHiddenType.addProperty("hiddenTools", "tool");
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badHiddenType).problem());

        JsonObject badHiddenEntry = new JsonObject();
        JsonArray entries = new JsonArray();
        entries.add(42);
        badHiddenEntry.add("hiddenTools", entries);
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badHiddenEntry).problem());

        JsonObject badEnabled = new JsonObject();
        badEnabled.addProperty("enabled", "yes");
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, badEnabled).problem());

        // 坏字段不能把旁边的合法字段先写进去
        JsonObject mixed = new JsonObject();
        mixed.addProperty("host", "127.0.0.2");
        mixed.addProperty("enabled", "true");
        assertNotNull(desk.handle(OWNER, LibraryDesk.MCP_SERVER, LibraryDesk.PUT, mixed).problem());
        assertFalse(mcpMode.enabled());
        assertEquals("127.0.0.1", mcpMode.config().host());
    }
}
