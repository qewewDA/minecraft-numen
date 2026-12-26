package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.NumenIo;
import com.dwinovo.numen.api.agent.http.CancelToken;
import com.dwinovo.numen.api.agent.inbox.EventQueue;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.loop.Cause;
import com.dwinovo.numen.api.agent.loop.ModelOutcome;
import com.dwinovo.numen.api.agent.loop.ModelPort;
import com.dwinovo.numen.api.agent.loop.ModelRequest;
import com.dwinovo.numen.api.agent.tool.NumenTool;
import com.dwinovo.numen.api.agent.tool.ToolBook;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.seat.Catalog;
import com.dwinovo.numen.api.seat.SeatClient;
import com.dwinovo.numen.api.seat.SeatMethods;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.mcp.rpc.RpcError;
import com.dwinovo.numen.mcp.rpc.RpcMessage;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientBrainsTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID HER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    private static final Mind NO_OP_MIND = new Mind() {
        @Override
        public Cause unavailable(EntryId provider) {
            return null;
        }

        @Override
        public LlmEndpoint endpoint(EntryId provider) {
            return LlmEndpoint.unresolved("");
        }

        @Override
        public void ask(EntryId provider, UUID companion, ModelRequest request, CancelToken cancel,
                        Consumer<ModelPort.Delta> onDelta, Consumer<ModelOutcome> onDone) {
        }
    };

    private static final ToolBook EMPTY_TOOLS = new ToolBook() {
        @Override
        public List<NumenTool> all() {
            return List.of();
        }

        @Override
        public NumenTool resolve(String name) {
            return null;
        }
    };

    private static final class StubSeat {
        final Deque<JsonPrimitive> openIds = new ArrayDeque<>();
        final Deque<JsonPrimitive> catalogIds = new ArrayDeque<>();
        final AtomicInteger openCalls = new AtomicInteger();
        final AtomicInteger catalogCalls = new AtomicInteger();
        final AtomicInteger pictureCalls = new AtomicInteger();
        final SeatClient client;

        StubSeat(Queue<Runnable> main) {
            this.client = new SeatClient(main::add, Runnable::run, message -> {
                if (message instanceof RpcMessage.Request request) {
                    switch (request.method()) {
                        case SeatMethods.SEAT_OPEN -> {
                            openCalls.incrementAndGet();
                            openIds.addLast(request.id());
                        }
                        case SeatMethods.CATALOG_GET -> {
                            catalogCalls.incrementAndGet();
                            catalogIds.addLast(request.id());
                        }
                        case SeatMethods.PICTURE_GET -> {
                            pictureCalls.incrementAndGet();
                            fail(request.id(), "no picture");
                        }
                        default -> { }
                    }
                }
            });
        }

        void ok(JsonPrimitive id, JsonObject result) {
            client.receive(RpcMessage.Response.ok(id, result));
        }

        void fail(JsonPrimitive id, String message) {
            client.receive(RpcMessage.Response.failed(id, new RpcError(RpcError.INTERNAL_ERROR, message)));
        }

        void seatLost(UUID companion, String reason) {
            JsonObject params = new JsonObject();
            params.addProperty("companion", companion.toString());
            params.addProperty("reason", reason);
            client.receive(new RpcMessage.Notification(SeatMethods.SEAT_LOST, params));
        }

        void catalogChanged(UUID companion, String version) {
            JsonObject params = new JsonObject();
            params.addProperty("companion", companion.toString());
            params.addProperty("catalog", version);
            client.receive(new RpcMessage.Notification(SeatMethods.CATALOG_CHANGED, params));
        }

        static JsonObject openedJson(String sessionId, String pictureId) {
            JsonObject opening = new JsonObject();
            opening.addProperty("conversation", sessionId);
            opening.addProperty("last", 0);
            JsonArray rows = new JsonArray();
            if (pictureId != null) {
                JsonObject ref = new JsonObject();
                ref.addProperty("id", pictureId);
                ref.addProperty("media", "image/png");
                JsonArray pics = new JsonArray();
                pics.add(ref);
                JsonObject row = new JsonObject();
                row.addProperty("seq", 1);
                row.addProperty("kind", "user");
                row.addProperty("text", "<query>hi</query>");
                row.add("pictures", pics);
                rows.add(row);
            }
            opening.add("rows", rows);
            opening.add("goal", new JsonArray());

            JsonObject result = new JsonObject();
            result.addProperty("generation", 1);
            result.addProperty("catalog", "v1");
            result.add("conversation", opening);
            result.add("queue", new JsonArray());
            result.add("memory", new JsonArray());
            result.add("schedules", new JsonArray());
            result.addProperty("unread_contacts", 0);
            return result;
        }
    }

    @TempDir
    Path dir;

    private LoopHost newHost(UUID companion, StubSeat seat, Queue<Runnable> main, int seq) {
        Io io = NumenIo.inline("test");
        Home home = new Home(dir.resolve("her-" + seq), io);
        Home library = new Home(dir.resolve("lib-" + seq), io);
        LibraryHub hub = LibraryHub.local(library, Switches.inMemory(), List.of(), Set.of());
        return new LoopHost(new LoopHost.Parts(companion, OWNER, home, main::add, seat.client, NO_OP_MIND, EMPTY_TOOLS,
                () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "test",
                hub::library, id -> "owner", "test"));
    }

    private static void drain(Queue<Runnable> main) {
        for (Runnable task; (task = main.poll()) != null; ) {
            task.run();
        }
    }

    @Test
    void staleOpenFailureDoesNotReleaseNewHost() {
        Queue<Runnable> main = new ConcurrentLinkedQueue<>();
        StubSeat seat = new StubSeat(main);

        AtomicInteger created = new AtomicInteger();
        List<LoopHost> events = new ArrayList<>();
        ClientBrains brains = new ClientBrains(seat.client, main::add,
                id -> newHost(id, seat, main, created.incrementAndGet()));
        brains.onBrainChanged((id, host) -> events.add(host));

        brains.sit(Set.of(HER));
        LoopHost host1 = brains.get(HER);
        JsonPrimitive open1 = seat.openIds.removeFirst();

        seat.seatLost(HER, "replaced");
        drain(main);
        LoopHost host2 = brains.get(HER);
        assertTrue(host1 != host2);
        events.clear();

        seat.fail(open1, "stale open failure");
        drain(main);

        assertSame(host2, brains.get(HER), "stale open failure must not release host2");
        assertTrue(events.isEmpty(), "host2 must not receive a release event");
    }

    @Test
    void staleOpenCompletionSkipsCatalogRpcAndStaleCatalogFailureDoesNotReleaseNewHost() {
        Queue<Runnable> main = new ConcurrentLinkedQueue<>();
        StubSeat seat = new StubSeat(main);

        AtomicInteger created = new AtomicInteger();
        ClientBrains brains = new ClientBrains(seat.client, main::add,
                id -> newHost(id, seat, main, created.incrementAndGet()));

        brains.sit(Set.of(HER));
        JsonPrimitive open1 = seat.openIds.removeFirst();
        seat.seatLost(HER, "replaced");
        drain(main);
        LoopHost host2 = brains.get(HER);

        seat.ok(open1, StubSeat.openedJson(UUID.randomUUID().toString(), null));
        drain(main);
        assertEquals(0, seat.catalogCalls.get(), "replaced host1 must not trigger seat.catalog RPC");
        assertSame(host2, brains.get(HER));

        // Now test stale catalog failure after host replacement.
        brains.leave();
        drain(main);
        brains.sit(Set.of(HER));
        JsonPrimitive open3 = seat.openIds.removeLast();
        seat.ok(open3, StubSeat.openedJson(UUID.randomUUID().toString(), null));
        drain(main);
        assertEquals(1, seat.catalogCalls.get());
        JsonPrimitive catalog3 = seat.catalogIds.removeFirst();

        seat.seatLost(HER, "replaced again");
        drain(main);
        LoopHost host4 = brains.get(HER);

        seat.fail(catalog3, "stale catalog failure");
        drain(main);
        assertSame(host4, brains.get(HER), "stale catalog failure must not release host4");
    }

    @Test
    void staleCatalogCompletionSkipsRestorePicturesAndStaleRestoreFailureDoesNotReleaseNewHost() {
        Queue<Runnable> main = new ConcurrentLinkedQueue<>();
        StubSeat seat = new StubSeat(main);

        AtomicInteger created = new AtomicInteger();
        ClientBrains brains = new ClientBrains(seat.client, main::add,
                id -> newHost(id, seat, main, created.incrementAndGet()));

        brains.sit(Set.of(HER));
        JsonPrimitive open1 = seat.openIds.removeFirst();
        seat.ok(open1, StubSeat.openedJson(UUID.randomUUID().toString(), "pic-1"));
        drain(main);
        JsonPrimitive catalog1 = seat.catalogIds.removeFirst();

        seat.seatLost(HER, "replaced");
        drain(main);
        LoopHost host2 = brains.get(HER);

        seat.ok(catalog1, new JsonObject());
        drain(main);
        assertEquals(0, seat.pictureCalls.get(), "replaced host1 must not invoke restorePictures");
        assertSame(host2, brains.get(HER));
    }

    @Test
    void staleRefetchSuccessAndFailureDoNotInvokeOldHostCatalogChanged() {
        Queue<Runnable> main = new ConcurrentLinkedQueue<>();
        StubSeat seat = new StubSeat(main);

        AtomicInteger created = new AtomicInteger();
        ClientBrains brains = new ClientBrains(seat.client, main::add,
                id -> newHost(id, seat, main, created.incrementAndGet()));

        brains.sit(Set.of(HER));
        LoopHost host1 = brains.get(HER);
        Catalog initial = host1.catalog();

        seat.catalogChanged(HER, "v2");
        seat.catalogChanged(HER, "v3");
        drain(main);
        assertEquals(2, seat.catalogCalls.get());
        JsonPrimitive refetchOk = seat.catalogIds.removeFirst();
        JsonPrimitive refetchFail = seat.catalogIds.removeFirst();

        seat.seatLost(HER, "replaced");
        drain(main);
        LoopHost host2 = brains.get(HER);
        assertTrue(host1 != host2);

        JsonObject bad = new JsonObject();
        bad.addProperty("version", 999);
        seat.ok(refetchOk, bad);
        seat.fail(refetchFail, "stale refetch failure");
        drain(main);

        assertSame(initial, host1.catalog(), "stale refetch must not update host1 catalog");
        assertSame(host2, brains.get(HER), "stale refetch failure must not affect host2");
    }
}
