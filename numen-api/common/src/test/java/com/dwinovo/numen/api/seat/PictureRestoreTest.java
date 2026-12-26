package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.NumenIo;
import com.dwinovo.numen.api.agent.http.CancelToken;
import com.dwinovo.numen.api.agent.inbox.EventQueue;
import com.dwinovo.numen.api.agent.llm.ConvoState;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.llm.KeptPicture;
import com.dwinovo.numen.api.agent.llm.PictureRef;
import com.dwinovo.numen.api.agent.llm.Rows;
import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.loop.Cause;
import com.dwinovo.numen.api.agent.loop.ModelOutcome;
import com.dwinovo.numen.api.agent.loop.ModelPort;
import com.dwinovo.numen.api.agent.loop.ModelRequest;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.provider.Picture;
import com.dwinovo.numen.api.agent.tool.NumenTool;
import com.dwinovo.numen.api.agent.tool.ScriptTool;
import com.dwinovo.numen.api.agent.tool.ToolBook;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.mind.ClientBrains;
import com.dwinovo.numen.api.mind.LoopHost;
import com.dwinovo.numen.api.mind.Mind;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.mcp.rpc.RpcMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 打开会话时,还在上下文里的工具结果引用的图从服务端取回来、放进大脑手边的图,取齐了才算坐稳;服务端没有的那一张不阻塞打开。
 */
class PictureRestoreTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID HER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
    private static final Executor THREADS = Executors.newCachedThreadPool();

    private static final class Idle implements Mind {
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
    }

    private static final ToolBook SCRIPT_ONLY = new ToolBook() {
        private final NumenTool script = new ScriptTool();

        @Override
        public List<NumenTool> all() {
            return List.of(script);
        }

        @Override
        public NumenTool resolve(String name) {
            return script.name().equals(name) ? script : null;
        }
    };

    @TempDir
    Path dir;

    private final Queue<Runnable> clientMain = new ConcurrentLinkedQueue<>();
    private StubSeatWorld world;
    private Seats seats;
    private SeatPipe pipe;
    private ClientBrains brains;

    @BeforeEach
    void wire() {
        world = new StubSeatWorld().createdBy(HER, OWNER);
        seats = new Seats(world, THREADS);
        pipe = SeatPipe.connect(seats, OWNER, clientMain::add, THREADS);
        Io io = NumenIo.inline("test");
        LibraryHub hub = LibraryHub.local(new Home(dir.resolve("library"), io), Switches.inMemory(), List.of(), Set.of());
        brains = new ClientBrains(pipe.client(), clientMain::add, companion -> new LoopHost(new LoopHost.Parts(companion, OWNER,
                new Home(dir.resolve("her"), io), clientMain::add, pipe.client(), new Idle(), SCRIPT_ONLY, () -> false,
                () -> EventQueue.DEFAULT_LEVEL, bound -> "a persona", hub::library, id -> "主人", "test")));
        seats.bodyEntered(HER);
    }

    @AfterEach
    void unplug() {
        brains.leave();
        seats.clear();
        world.close();
    }

    private void until(String what, BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            for (Runnable task; (task = clientMain.poll()) != null; ) {
                task.run();
            }
            brains.tick();
            Thread.sleep(5);
        }
        assertTrue(done.getAsBoolean(), what);
    }

    private static List<JsonObject> turnWithPictures(List<PictureRef> refs) {
        Rows.Writer writer = new Rows.Writer("t");
        List<JsonObject> rows = new ArrayList<>();
        rows.addAll(writer.write(new ConvoState.Msg.User("<query>look</query>")));
        rows.addAll(writer.write(new ConvoState.Msg.Assistant(new AssistantTurn("",
                List.of(new LlmToolCall("c1", "Camera", "{}")), null))));
        rows.addAll(writer.write(new ConvoState.Msg.Tool("c1", ToolOutcome.success("shot",
                refs.stream().map(ref -> new KeptPicture(ref, "")).toList()))));
        return rows;
    }

    @Test
    void thePicturesStillInTheContextAreFetchedBeforeSheIsSeatedAndAMissingOneDoesNotBlockIt() throws Exception {
        SeatClient client = pipe.client();
        UUID session = client.open(HER).get(5, TimeUnit.SECONDS).conversation().conversation();
        Picture kept = new Picture("image/jpeg", new byte[] {1, 2, 3, (byte) 250});
        client.putPicture(HER, "kept", kept).get(5, TimeUnit.SECONDS);
        client.appendRows(HER, session, turnWithPictures(List.of(
                new PictureRef("kept", "image/jpeg"), new PictureRef("lost", "image/jpeg"))), List.of());

        brains.sit(Set.of(HER));
        until("she is seated", () -> brains.get(HER) != null && brains.get(HER).catalog() != Catalog.EMPTY);

        LoopHost host = brains.get(HER);
        assertArrayEquals(kept.data(), host.pictures().get("kept").data(), "it was in the cache by the time she was seated");
        assertNull(host.pictures().get("lost"), "the server does not have it, so it is not in the cache");
    }

    @Test
    void thePicturesAttachedToTheOwnersWordsAreFetchedBeforeSheIsSeated() throws Exception {
        SeatClient client = pipe.client();
        UUID session = client.open(HER).get(5, TimeUnit.SECONDS).conversation().conversation();
        Picture kept = new Picture("image/jpeg", new byte[] {9, 8, 7});
        client.putPicture(HER, "owner-kept", kept).get(5, TimeUnit.SECONDS);
        Rows.Writer writer = new Rows.Writer("t");
        List<JsonObject> rows = new ArrayList<>();
        rows.addAll(writer.write(new ConvoState.Msg.User("<query>look</query>", false, "player@ab12cd",
                List.of(new PictureRef("owner-kept", "image/jpeg"), new PictureRef("owner-lost", "image/jpeg")))));
        client.appendRows(HER, session, rows, List.of());

        brains.sit(Set.of(HER));
        until("she is seated", () -> brains.get(HER) != null && brains.get(HER).catalog() != Catalog.EMPTY);

        LoopHost host = brains.get(HER);
        assertArrayEquals(kept.data(), host.pictures().get("owner-kept").data());
        assertNull(host.pictures().get("owner-lost"), "the server does not have it, so it is not in the cache");
    }

    private static final class PictureSpy {
        final AtomicInteger getCount = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final AtomicInteger failRemaining = new AtomicInteger();
        final Set<JsonPrimitive> pendingIds = ConcurrentHashMap.newKeySet();
        volatile long delayMillis;
        final SeatClient client;

        PictureSpy(Seats seats, UUID owner, Queue<Runnable> main) {
            SeatClient[] holder = new SeatClient[1];
            SeatConnection server = seats.connectionOf(owner, message -> {
                if (message instanceof RpcMessage.Response response && pendingIds.remove(response.id())) {
                    inFlight.decrementAndGet();
                }
                holder[0].receive(message);
            });
            SeatClient created = new SeatClient(main::add, THREADS, message -> {
                if (message instanceof RpcMessage.Request request
                        && SeatMethods.PICTURE_GET.equals(request.method())) {
                    getCount.incrementAndGet();
                    if (failRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                        throw new IOException("simulated picture fetch failure");
                    }
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    pendingIds.add(request.id());
                    long delay = delayMillis;
                    THREADS.execute(() -> {
                        if (delay > 0) {
                            try {
                                Thread.sleep(delay);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        server.receive(request);
                    });
                    return;
                }
                server.receive(message);
            });
            holder[0] = created;
            this.client = created;
        }
    }

    private ClientBrains brainsFor(SeatClient client, String homeName) {
        Io io = NumenIo.inline("test");
        LibraryHub hub = LibraryHub.local(new Home(dir.resolve(homeName + "-lib"), io), Switches.inMemory(), List.of(), Set.of());
        return new ClientBrains(client, clientMain::add, companion -> new LoopHost(new LoopHost.Parts(companion, OWNER,
                new Home(dir.resolve(homeName), io), clientMain::add, client, new Idle(), SCRIPT_ONLY, () -> false,
                () -> EventQueue.DEFAULT_LEVEL, bound -> "a persona", hub::library, id -> "主人", "test")));
    }

    private static EventQueue.Entry queuedWithPictures(String words, List<PictureRef> refs) {
        return EventQueue.said(words, 0L, "player@ab12cd", null, System.currentTimeMillis(), refs);
    }

    @Test
    void aPictureInTheQueueNotYetInHistoryIsRestoredWithBytesAndMimeType() throws Exception {
        SeatClient client = pipe.client();
        client.open(HER).get(5, TimeUnit.SECONDS);
        Picture queued = new Picture("image/png", new byte[] {10, 20, 30, 40});
        client.putPicture(HER, "q-only", queued).get(5, TimeUnit.SECONDS);
        client.pushQueue(HER, List.of(queuedWithPictures("look", List.of(new PictureRef("q-only", "image/png")))))
                .get(5, TimeUnit.SECONDS);

        brains.sit(Set.of(HER));
        until("she is seated", () -> brains.get(HER) != null && brains.get(HER).catalog() != Catalog.EMPTY);

        Picture restored = brains.get(HER).pictures().get("q-only");
        assertNotNull(restored);
        assertArrayEquals(queued.data(), restored.data());
        assertEquals("image/png", restored.mediaType());
    }

    @Test
    void historyAndQueuePicturesMergeAndDeduplicateByIdSoEachIdIsFetchedOnce() throws Exception {
        SeatClient setup = pipe.client();
        UUID session = setup.open(HER).get(5, TimeUnit.SECONDS).conversation().conversation();
        Picture historyOnly = new Picture("image/jpeg", new byte[] {1, 2, 3});
        Picture shared = new Picture("image/jpeg", new byte[] {4, 5, 6});
        Picture queueOnly = new Picture("image/png", new byte[] {7, 8, 9});
        setup.putPicture(HER, "h-only", historyOnly).get(5, TimeUnit.SECONDS);
        setup.putPicture(HER, "shared", shared).get(5, TimeUnit.SECONDS);
        setup.putPicture(HER, "q-only", queueOnly).get(5, TimeUnit.SECONDS);
        setup.appendRows(HER, session, turnWithPictures(List.of(
                new PictureRef("h-only", "image/jpeg"),
                new PictureRef("shared", "image/jpeg"))), List.of());
        until("history rows written", () -> !world.rows(HER).isEmpty());
        setup.pushQueue(HER, List.of(queuedWithPictures("look", List.of(
                new PictureRef("shared", "image/png"),
                new PictureRef("q-only", "image/png"))))).get(5, TimeUnit.SECONDS);

        pipe.disconnect();
        PictureSpy spy = new PictureSpy(seats, OWNER, clientMain);
        ClientBrains spyBrains = brainsFor(spy.client, "spy-dedup");
        try {
            spyBrains.sit(Set.of(HER));
            until("she is seated", () -> spyBrains.get(HER) != null && spyBrains.get(HER).catalog() != Catalog.EMPTY);

            LoopHost host = spyBrains.get(HER);
            assertEquals(3, spy.getCount.get(), "shared id with different mediaType must be fetched only once");
            assertArrayEquals(historyOnly.data(), host.pictures().get("h-only").data());
            assertArrayEquals(shared.data(), host.pictures().get("shared").data());
            assertArrayEquals(queueOnly.data(), host.pictures().get("q-only").data());
        } finally {
            spyBrains.leave();
        }
    }

    @Test
    void afterClearQueuedPictureIsRestoredAndOldHistoryPictureIsNotFetched() throws Exception {
        SeatClient setup = pipe.client();
        UUID session = setup.open(HER).get(5, TimeUnit.SECONDS).conversation().conversation();
        Picture oldHistory = new Picture("image/jpeg", new byte[] {11, 22});
        Picture queued = new Picture("image/png", new byte[] {33, 44, 55});
        setup.putPicture(HER, "old", oldHistory).get(5, TimeUnit.SECONDS);
        setup.putPicture(HER, "queued", queued).get(5, TimeUnit.SECONDS);
        setup.appendRows(HER, session, turnWithPictures(List.of(new PictureRef("old", "image/jpeg"))), List.of());
        until("history rows written", () -> !world.rows(HER).isEmpty());
        setup.pushQueue(HER, List.of(queuedWithPictures("after clear", List.of(new PictureRef("queued", "image/png")))))
                .get(5, TimeUnit.SECONDS);
        UUID cleared = UUID.randomUUID();
        setup.newConversation(HER, cleared, List.of());
        until("new conversation active", () -> cleared.toString().equals(String.valueOf(world.conversation(HER))));

        pipe.disconnect();
        PictureSpy spy = new PictureSpy(seats, OWNER, clientMain);
        ClientBrains spyBrains = brainsFor(spy.client, "spy-clear");
        try {
            spyBrains.sit(Set.of(HER));
            until("she is seated", () -> spyBrains.get(HER) != null && spyBrains.get(HER).catalog() != Catalog.EMPTY);

            LoopHost host = spyBrains.get(HER);
            assertEquals(1, spy.getCount.get(), "only the queued picture should be fetched after clear");
            assertNull(host.pictures().get("old"));
            assertArrayEquals(queued.data(), host.pictures().get("queued").data());
            assertEquals("image/png", host.pictures().get("queued").mediaType());
        } finally {
            spyBrains.leave();
        }
    }

    @Test
    void atMostFourPicturesAreFetchedConcurrentlyAndAllTwelveAreRestored() throws Exception {
        SeatClient setup = pipe.client();
        UUID session = setup.open(HER).get(5, TimeUnit.SECONDS).conversation().conversation();
        List<PictureRef> historyRefs = new ArrayList<>();
        List<PictureRef> queueRefs = new ArrayList<>();
        List<Picture> expected = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String id = "p" + i;
            Picture pic = new Picture("image/png", new byte[] {(byte) i, (byte) (i + 1)});
            expected.add(pic);
            setup.putPicture(HER, id, pic).get(5, TimeUnit.SECONDS);
            PictureRef ref = new PictureRef(id, "image/png");
            if (i < 6) {
                historyRefs.add(ref);
            } else {
                queueRefs.add(ref);
            }
        }
        setup.appendRows(HER, session, turnWithPictures(historyRefs), List.of());
        until("history rows written", () -> !world.rows(HER).isEmpty());
        setup.pushQueue(HER, List.of(queuedWithPictures("many", queueRefs))).get(5, TimeUnit.SECONDS);

        pipe.disconnect();
        PictureSpy spy = new PictureSpy(seats, OWNER, clientMain);
        spy.delayMillis = 40;
        ClientBrains spyBrains = brainsFor(spy.client, "spy-cap");
        try {
            spyBrains.sit(Set.of(HER));
            until("she is seated", () -> spyBrains.get(HER) != null && spyBrains.get(HER).catalog() != Catalog.EMPTY);

            LoopHost host = spyBrains.get(HER);
            assertEquals(12, spy.getCount.get());
            assertTrue(spy.maxInFlight.get() >= 1 && spy.maxInFlight.get() <= 4,
                    "expected concurrency <= 4, saw " + spy.maxInFlight.get());
            for (int i = 0; i < 12; i++) {
                Picture actual = host.pictures().get("p" + i);
                assertNotNull(actual, "missing p" + i);
                assertArrayEquals(expected.get(i).data(), actual.data());
            }
        } finally {
            spyBrains.leave();
        }
    }

    @Test
    void badReferencesAndSingleFetchFailureDoNotBlockAttach() throws Exception {
        SeatClient setup = pipe.client();
        setup.open(HER).get(5, TimeUnit.SECONDS);
        Picture good1 = new Picture("image/png", new byte[] {5, 6});
        Picture good2 = new Picture("image/png", new byte[] {7, 8});
        setup.putPicture(HER, "good-1", good1).get(5, TimeUnit.SECONDS);
        setup.putPicture(HER, "good-2", good2).get(5, TimeUnit.SECONDS);
        setup.pushQueue(HER, List.of(queuedWithPictures("mixed", List.of(
                new PictureRef("", "image/png"),
                new PictureRef("   ", "image/png"),
                new PictureRef("good-1", "image/png"),
                new PictureRef("good-2", "image/png"),
                new PictureRef("missing", "image/png"))))).get(5, TimeUnit.SECONDS);

        pipe.disconnect();
        PictureSpy spy = new PictureSpy(seats, OWNER, clientMain);
        spy.failRemaining.set(1);
        ClientBrains spyBrains = brainsFor(spy.client, "spy-fail");
        try {
            spyBrains.sit(Set.of(HER));
            until("she is seated", () -> spyBrains.get(HER) != null && spyBrains.get(HER).catalog() != Catalog.EMPTY);

            LoopHost host = spyBrains.get(HER);
            assertEquals(3, spy.getCount.get(), "blank references must be skipped before fetching");
            assertNull(host.pictures().get("missing"));
            int restoredGood = (host.pictures().get("good-1") != null ? 1 : 0)
                    + (host.pictures().get("good-2") != null ? 1 : 0);
            assertTrue(restoredGood >= 1, "a single failed fetch must not abort restoring remaining pictures");
            if (host.pictures().get("good-1") != null) {
                assertArrayEquals(good1.data(), host.pictures().get("good-1").data());
            }
            if (host.pictures().get("good-2") != null) {
                assertArrayEquals(good2.data(), host.pictures().get("good-2").data());
            }
        } finally {
            spyBrains.leave();
        }
    }
}
