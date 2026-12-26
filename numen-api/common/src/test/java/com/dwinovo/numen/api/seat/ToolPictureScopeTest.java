package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.NumenIo;
import com.dwinovo.numen.api.agent.catalog.ThinkingTable;
import com.dwinovo.numen.api.agent.http.CancelToken;
import com.dwinovo.numen.api.agent.inbox.EventQueue;
import com.dwinovo.numen.api.agent.llm.ConvoState;
import com.dwinovo.numen.api.agent.llm.KeptPicture;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.loop.Cause;
import com.dwinovo.numen.api.agent.loop.LoopEvent;
import com.dwinovo.numen.api.agent.loop.ModelOutcome;
import com.dwinovo.numen.api.agent.loop.ModelPort;
import com.dwinovo.numen.api.agent.loop.ModelRequest;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.agent.loop.ToolPort;
import com.dwinovo.numen.api.agent.memory.NoteBook;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.provider.ModelSpec;
import com.dwinovo.numen.api.agent.provider.Picture;
import com.dwinovo.numen.api.agent.provider.RequestOptions;
import com.dwinovo.numen.api.agent.provider.Usage;
import com.dwinovo.numen.api.agent.skill.SkillRegistry;
import com.dwinovo.numen.api.agent.tool.CompanionToolPort;
import com.dwinovo.numen.api.agent.tool.NumenTool;
import com.dwinovo.numen.api.agent.tool.QuestionDesk;
import com.dwinovo.numen.api.agent.tool.ToolAnchor;
import com.dwinovo.numen.api.agent.tool.ToolBook;
import com.dwinovo.numen.api.agent.tool.ToolCall;
import com.dwinovo.numen.api.contact.Reply;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.mind.LoopHost;
import com.dwinovo.numen.api.mind.Mind;
import com.dwinovo.numen.api.mind.Slot;
import com.dwinovo.numen.api.program.ProgramHost;
import com.dwinovo.numen.api.scene.SceneReply;
import com.dwinovo.numen.api.scene.SceneRequest;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.mcp.rpc.RpcMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证工具图片按单次调用作用域({@code ToolPictureScope})登记、交接与回收:
 * 未进入结果信封的图立即回收,异常/切断/抢先/外接中断/滞后上传/作用域重叠/dispose 均不泄漏也不复活缓存。
 */
class ToolPictureScopeTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID HER = UUID.fromString("00000000-0000-0000-0000-0000000000c2");
    private static final ExecutorService THREADS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "tool-picture-scope-test");
        thread.setDaemon(true);
        return thread;
    });

    @AfterAll
    static void shutDownThreads() {
        THREADS.shutdownNow();
    }

    private static final LlmEndpoint IMAGE_ENDPOINT = new LlmEndpoint(
            "p", "https://example.test", Map.of(), "k", "",
            new ModelSpec("m", ThinkingTable.AUTO_ONLY, true, true),
            64_000, LlmEndpoint.unresolved("").compat(), RequestOptions.NONE, 16_384, 20_000);

    private static final class ScriptedMind implements Mind {
        final Deque<ModelOutcome> replies = new ArrayDeque<>();
        final List<ModelRequest> asked = new ArrayList<>();

        ScriptedMind say(String text) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn(text, List.of(), null), Usage.ZERO));
            return this;
        }

        ScriptedMind call(String id, String tool) {
            replies.add(new ModelOutcome.Answered(
                    new AssistantTurn("", List.of(new LlmToolCall(id, tool, "{}")), null), Usage.ZERO));
            return this;
        }

        @Override
        public Cause unavailable(EntryId provider) {
            return null;
        }

        @Override
        public LlmEndpoint endpoint(EntryId provider) {
            return IMAGE_ENDPOINT;
        }

        @Override
        public void ask(EntryId provider, UUID companion, ModelRequest request, CancelToken cancel,
                        Consumer<ModelPort.Delta> onDelta, Consumer<ModelOutcome> onDone) {
            asked.add(request);
            ModelOutcome next = replies.poll();
            if (next != null) {
                onDone.accept(next);
            }
        }
    }

    private static final class FunctionalTool implements NumenTool {
        private final String name;
        private final boolean returnsPictures;
        private final boolean waitsForOwner;
        private final Consumer<ToolCall> body;

        FunctionalTool(String name, boolean returnsPictures, boolean waitsForOwner, Consumer<ToolCall> body) {
            this.name = name;
            this.returnsPictures = returnsPictures;
            this.waitsForOwner = waitsForOwner;
            this.body = body;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return name;
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of("type", "object");
        }

        @Override
        public boolean returnsPictures() {
            return returnsPictures;
        }

        @Override
        public boolean waitsForOwner() {
            return waitsForOwner;
        }

        @Override
        public void invoke(ToolCall call) {
            body.accept(call);
        }
    }

    private static final class MutableToolBook implements ToolBook {
        private final Map<String, NumenTool> tools = new LinkedHashMap<>();

        void put(NumenTool tool) {
            tools.put(tool.name(), tool);
        }

        @Override
        public List<NumenTool> all() {
            return List.copyOf(tools.values());
        }

        @Override
        public NumenTool resolve(String name) {
            return tools.get(name);
        }
    }

    private static final class InterceptedSeat {
        final SeatClient client;
        final SeatConnection server;
        final AtomicBoolean holdEvents = new AtomicBoolean();
        final Queue<RpcMessage> heldEvents = new ConcurrentLinkedQueue<>();
        volatile BiConsumer<RpcMessage.Request, InterceptedSeat> onRequest;

        InterceptedSeat(Seats seats, UUID owner, Queue<Runnable> main) {
            SeatClient[] holder = new SeatClient[1];
            this.server = seats.connectionOf(owner, message -> {
                if (holdEvents.get()
                        && message instanceof RpcMessage.Notification n
                        && SeatMethods.EVENTS_NEW.equals(n.method())) {
                    heldEvents.add(message);
                    return;
                }
                holder[0].receive(message);
            });
            SeatClient created = new SeatClient(main::add, THREADS, message -> {
                if (message instanceof RpcMessage.Request req) {
                    BiConsumer<RpcMessage.Request, InterceptedSeat> hook = onRequest;
                    if (hook != null) {
                        hook.accept(req, this);
                        return;
                    }
                }
                server.receive(message);
            });
            holder[0] = created;
            this.client = created;
        }
    }

    @TempDir
    Path dir;

    private final Queue<Runnable> clientMain = new ConcurrentLinkedQueue<>();
    private StubSeatWorld world;
    private Seats seats;
    private InterceptedSeat intercepted;
    private ScriptedMind model;
    private MutableToolBook toolBook;
    private LoopHost host;

    @BeforeEach
    void setUp() throws Exception {
        world = new StubSeatWorld().createdBy(HER, OWNER);
        seats = new Seats(world, THREADS);
        intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        model = new ScriptedMind();
        toolBook = new MutableToolBook();
        Io io = NumenIo.inline("test");
        Home home = new Home(dir.resolve("her"), io);
        Home library = new Home(dir.resolve("library"), io);
        LibraryHub hub = LibraryHub.local(library, Switches.inMemory(), List.of(), Set.of());
        host = new LoopHost(new LoopHost.Parts(
                HER, OWNER, home, clientMain::add, intercepted.client, model, toolBook,
                () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "a test persona",
                hub::library, id -> "主人", "test"));
        host.bind(Slot.PERSONA, new EntryId("my", "test"));
        seats.bodyEntered(HER);
        Opened opened = intercepted.client.open(HER).get(5, TimeUnit.SECONDS);
        host.attach(opened, Catalog.fromJson(intercepted.client.catalog(HER).get(5, TimeUnit.SECONDS)));
    }

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.dispose();
        }
        if (seats != null) {
            seats.clear();
        }
        if (world != null) {
            world.close();
        }
    }

    private void drainMain() {
        for (Runnable task; (task = clientMain.poll()) != null; ) {
            task.run();
        }
    }

    private void until(String what, BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            drainMain();
            host.tick();
            Thread.sleep(5);
        }
        assertTrue(done.getAsBoolean(), what);
    }

    private static Picture jpeg(int width, int height) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Picture("image/jpeg", bytes.toByteArray());
    }

    private static Picture noisyJpeg(int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(42L);
        for (int y = 0; y < height; y += 4) {
            for (int x = 0; x < width; x += 4) {
                int rgb = random.nextInt(0x1000000);
                for (int dy = 0; dy < 4 && y + dy < height; dy++) {
                    for (int dx = 0; dx < 4 && x + dx < width; dx++) {
                        img.setRGB(x + dx, y + dy, rgb);
                    }
                }
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "jpeg", bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Picture("image/jpeg", bytes.toByteArray());
    }

    private static String firstToolResult(ModelRequest request) {
        return request.messages().stream()
                .filter(ConvoState.Msg.Tool.class::isInstance)
                .map(m -> ((ConvoState.Msg.Tool) m).content())
                .findFirst().orElse("");
    }

    private KeptPicture keepNow(ToolCall call, Picture picture) {
        return awaitPicture(call.ctx().keepPicture(picture));
    }

    private KeptPicture awaitPicture(CompletableFuture<KeptPicture> future) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!future.isDone() && System.nanoTime() < deadline) {
            drainMain();
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for keepPicture", e);
            }
        }
        assertTrue(future.isDone(), "keepPicture timed out");
        return future.join();
    }

    @Test
    void multiPicturePartialReturnPrunesUnreturnedAndKeepsReturned() throws Exception {
        Picture keptPic = jpeg(8, 8);
        Picture droppedPic = jpeg(12, 12);
        AtomicReference<String> keptId = new AtomicReference<>();
        AtomicReference<String> droppedId = new AtomicReference<>();
        toolBook.put(new FunctionalTool("MultiShot", true, false, call -> {
            KeptPicture first = keepNow(call, keptPic);
            KeptPicture second = keepNow(call, droppedPic);
            keptId.set(first.ref().id());
            droppedId.set(second.ref().id());
            call.complete(ToolOutcome.success("partial", List.of(first)));
        }));

        model.call("call-partial", "MultiShot").say("看到了第一张");
        host.submitPrompt("拍两张只返一张");
        until("model received tool result", () -> model.asked.size() == 2);

        assertNotNull(host.pictures().get(keptId.get()), "returned picture must stay cached");
        assertArrayEquals(keptPic.data(), host.pictures().get(keptId.get()).data());
        assertNull(host.pictures().get(droppedId.get()), "unreturned picture must be pruned immediately");
        assertEquals(1, host.pictures().size());
    }

    @Test
    void throwingToolReleasesAndPrunesKeptPictures() throws Exception {
        Picture orphan = jpeg(10, 10);
        AtomicReference<String> orphanId = new AtomicReference<>();
        AtomicBoolean sawInCacheBeforeThrow = new AtomicBoolean();
        toolBook.put(new FunctionalTool("ExplodingCam", true, false, call -> {
            KeptPicture kept = keepNow(call, orphan);
            orphanId.set(kept.ref().id());
            sawInCacheBeforeThrow.set(host.pictures().get(kept.ref().id()) != null);
            throw new IllegalStateException("camera exploded");
        }));

        model.call("call-throw", "ExplodingCam").say("出错了");
        host.submitPrompt("拍照");
        until("model saw failure result", () -> model.asked.size() == 2);

        assertTrue(sawInCacheBeforeThrow.get(), "picture was cached before tool threw");
        assertTrue(ToolOutcome.failed(firstToolResult(model.asked.get(1))));
        assertNull(host.pictures().get(orphanId.get()), "picture from throwing tool must be pruned");
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());
    }

    @Test
    void haltReleasesToolPicturesWhilePreservingConvoAndPendingPromptPictures() throws Exception {
        Picture historyPic = jpeg(6, 6);
        Picture promptPic = jpeg(7, 7);
        Picture toolPic = jpeg(9, 9);
        AtomicReference<String> historyId = new AtomicReference<>();
        AtomicReference<String> toolId = new AtomicReference<>();
        CompletableFuture<Void> toolHolding = new CompletableFuture<>();

        toolBook.put(new FunctionalTool("KeepShot", true, false, call -> {
            KeptPicture kept = keepNow(call, historyPic);
            historyId.set(kept.ref().id());
            call.complete(ToolOutcome.success("saved", List.of(kept)));
        }));
        toolBook.put(new FunctionalTool("HangShot", true, false, call -> {
            KeptPicture kept = keepNow(call, toolPic);
            toolId.set(kept.ref().id());
            toolHolding.complete(null);
        }));

        model.call("c-hist", "KeepShot").say("已记住").call("c-hang", "HangShot");
        host.submitPrompt("先存一张");
        until("first turn done", () -> model.asked.size() == 2 && host.status().phase() == null);
        assertNotNull(host.pictures().get(historyId.get()));

        // 让第二轮的工具先挂起并持有未返回的图
        host.submitPrompt("再拍一张");
        until("hanging tool kept picture", toolHolding::isDone);
        assertNotNull(host.pictures().get(toolId.get()));

        // 扣住服务端 events/new,让主人上传的新图处于 pendingPromptPictures 中
        intercepted.holdEvents.set(true);
        CompletableFuture<List<String>> promptSent = host.submitPrompt("附一张未确认的图", List.of(promptPic));
        until("prompt upload completed", promptSent::isDone);
        String promptId = promptSent.get(1, TimeUnit.SECONDS).get(0);
        assertNotNull(host.pictures().get(promptId));

        host.abort();
        drainMain();
        host.tick();
        drainMain();

        assertNull(host.pictures().get(toolId.get()), "halt must release and prune in-flight tool picture");
        assertNotNull(host.pictures().get(historyId.get()), "history picture in convo must survive halt");
        assertNotNull(host.pictures().get(promptId), "unconfirmed prompt picture must survive halt");
    }

    @Test
    void preemptReleasesWaitsForOwnerToolPicturesWithoutHalted() throws Exception {
        Picture toolPic = jpeg(11, 11);
        AtomicReference<String> toolId = new AtomicReference<>();
        CompletableFuture<Void> waiting = new CompletableFuture<>();
        AtomicInteger haltedCount = new AtomicInteger();
        host.subscribe(event -> {
            if (event instanceof LoopEvent.Halted) {
                haltedCount.incrementAndGet();
            }
        });

        toolBook.put(new FunctionalTool("WaitCam", true, true, call -> {
            KeptPicture kept = keepNow(call, toolPic);
            toolId.set(kept.ref().id());
            waiting.complete(null);
        }));

        model.call("call-wait", "WaitCam").say("收到急件");
        host.submitPrompt("拍照等确认");
        until("tool waiting for owner", waiting::isDone);
        assertNotNull(host.pictures().get(toolId.get()));

        host.submitPrompt("急件打断");
        until("model resumed after preempt", () -> model.asked.size() == 2);

        assertEquals(0, haltedCount.get(), "preempt must not emit Halted");
        assertTrue(firstToolResult(model.asked.get(1)).contains("Stopped before your owner answered"));
        assertNull(host.pictures().get(toolId.get()), "preempt must release and prune tool picture");
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());
    }

    @Test
    void runExternalPartialReturnAndHaltReleaseToolPictures() throws Exception {
        Picture keptPic = jpeg(6, 6);
        Picture droppedPic = jpeg(8, 8);
        Picture haltedPic = jpeg(10, 10);
        AtomicReference<String> keptId = new AtomicReference<>();
        AtomicReference<String> droppedId = new AtomicReference<>();
        AtomicReference<String> haltedId = new AtomicReference<>();
        CompletableFuture<Void> extHanging = new CompletableFuture<>();

        toolBook.put(new FunctionalTool("ExtMulti", true, false, call -> {
            KeptPicture first = keepNow(call, keptPic);
            KeptPicture second = keepNow(call, droppedPic);
            keptId.set(first.ref().id());
            droppedId.set(second.ref().id());
            call.complete(ToolOutcome.success("ext partial", List.of(first)));
        }));
        toolBook.put(new FunctionalTool("ExtHang", true, false, call -> {
            KeptPicture kept = keepNow(call, haltedPic);
            haltedId.set(kept.ref().id());
            extHanging.complete(null);
        }));

        CompletableFuture<String> done1 = new CompletableFuture<>();
        assertTrue(host.runExternal(new LlmToolCall("ext-1", "ExtMulti", "{}"), done1::complete));
        until("external call finished", done1::isDone);

        assertNotNull(host.pictures().get(keptId.get()), "returned picture in runExternal must stay cached");
        assertNull(host.pictures().get(droppedId.get()), "unreturned picture in runExternal must be pruned");
        assertEquals(1, host.pictures().size());

        CompletableFuture<String> done2 = new CompletableFuture<>();
        assertTrue(host.runExternal(new LlmToolCall("ext-2", "ExtHang", "{}"), done2::complete));
        until("external hanging tool kept picture", extHanging::isDone);
        assertNotNull(host.pictures().get(haltedId.get()));

        host.abort();
        drainMain();
        host.tick();
        drainMain();

        assertNull(host.pictures().get(haltedId.get()), "halt during runExternal must release and prune tool picture");
        assertNotNull(host.pictures().get(keptId.get()), "earlier picture in convo must survive halt");
        assertEquals(1, host.pictures().size());
    }

    @Test
    void latePictureCallbacksAfterScopeCloseDoNotSendPutOrReviveCache() throws Exception {
        AtomicInteger putCount = new AtomicInteger();
        CompletableFuture<JsonPrimitive> holdPutId = new CompletableFuture<>();
        AtomicBoolean holdPut = new AtomicBoolean();
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.PICTURE_PUT.equals(req.method())) {
                putCount.incrementAndGet();
                if (holdPut.get()) {
                    holdPutId.complete(req.id());
                    return;
                }
            }
            s.server.receive(req);
        };

        // 场景 A: 大图尚未过 PictureGate.admit 时作用域已关闭 -> 不得发出 putPicture
        Picture bigPic = noisyJpeg(2400, 1600);
        AtomicReference<CompletableFuture<KeptPicture>> earlyClosedFuture = new AtomicReference<>();
        toolBook.put(new FunctionalTool("CloseBeforeAdmit", true, false, call -> {
            earlyClosedFuture.set(call.ctx().keepPicture(bigPic));
            call.complete(ToolOutcome.success("closed early"));
        }));

        model.call("c-admit", "CloseBeforeAdmit").say("好");
        host.submitPrompt("提前结束");
        until("early close finished", () -> earlyClosedFuture.get() != null && earlyClosedFuture.get().isDone());
        until("first turn completed", () -> model.asked.size() == 2 && host.status().phase() == null);

        assertTrue(earlyClosedFuture.get().isCompletedExceptionally(),
                "keepPicture whose scope closed before admit must fail");
        assertEquals(0, putCount.get(), "must not send putPicture after scope already closed");
        assertEquals(0, host.pictures().size());

        // 场景 B: putPicture 已在飞时关闭作用域 -> 晚到 ACK 不得复活 pin 或缓存
        holdPut.set(true);
        AtomicReference<CompletableFuture<KeptPicture>> inFlightFuture = new AtomicReference<>();
        AtomicReference<ToolCall> activeCall = new AtomicReference<>();
        toolBook.put(new FunctionalTool("CloseDuringPut", true, false, call -> {
            activeCall.set(call);
            inFlightFuture.set(call.ctx().keepPicture(jpeg(4, 4)));
        }));

        model.call("c-put", "CloseDuringPut").say("结束");
        host.submitPrompt("上传途中关闭");
        until("putPicture in flight", holdPutId::isDone);
        JsonPrimitive putId = holdPutId.getNow(null);

        activeCall.get().complete(ToolOutcome.success("done before ack"));
        until("scope closed before put ack", () -> model.asked.size() == 4 && host.status().phase() == null);

        intercepted.client.receive(RpcMessage.Response.ok(putId, new JsonObject()));
        until("in-flight keepPicture settled", () -> inFlightFuture.get().isDone());
        drainMain();

        assertTrue(inFlightFuture.get().isCompletedExceptionally(),
                "late putPicture ack after scope close must fail");
        assertEquals(0, host.pictures().size(), "late putPicture ack must not revive picture cache");
        assertEquals(0L, host.pictures().totalBytes());
    }

    @Test
    void overlappingScopesAndSameCallIdRemainIsolated() throws Exception {
        Picture pic1 = jpeg(5, 5);
        Picture pic2 = jpeg(6, 6);
        Picture picOther = jpeg(7, 7);
        AtomicReference<String> id1 = new AtomicReference<>();
        AtomicReference<String> id2 = new AtomicReference<>();
        AtomicReference<String> idOther = new AtomicReference<>();
        AtomicReference<ToolAnchor.Scoped> sameIdSecond = new AtomicReference<>();
        AtomicReference<ToolAnchor.Scoped> otherScope = new AtomicReference<>();

        toolBook.put(new FunctionalTool("OverlapCam", true, false, call -> {
            ToolAnchor.Scoped dup = call.ctx().forCall(call.id());
            ToolAnchor.Scoped other = call.ctx().forCall("other-call");
            sameIdSecond.set(dup);
            otherScope.set(other);

            KeptPicture k1 = keepNow(call, pic1);
            CompletableFuture<KeptPicture> f2 = dup.anchor().keepPicture(pic2);
            KeptPicture k2 = awaitPicture(f2);
            CompletableFuture<KeptPicture> fOther = other.anchor().keepPicture(picOther);
            KeptPicture kOther = awaitPicture(fOther);
            id1.set(k1.ref().id());
            id2.set(k2.ref().id());
            idOther.set(kOther.ref().id());
            call.complete(ToolOutcome.success("only first", List.of(k1)));
        }));

        model.call("dup-id", "OverlapCam").say("完成");
        host.submitPrompt("重叠测试");
        until("first scope finished", () -> model.asked.size() == 2 && host.status().phase() == null);

        // 第一个 dup-id 作用域关闭后,同 callId 的第二个作用域与另一 callId 作用域的图仍须保留
        assertNotNull(host.pictures().get(id1.get()), "first picture returned to convo must remain");
        assertNotNull(host.pictures().get(id2.get()), "second scope with same callId must stay isolated");
        assertNotNull(host.pictures().get(idOther.get()), "different callId scope must stay isolated");

        // 关闭同 callId 的第二个作用域:仅回收 id2,idOther 仍保留
        sameIdSecond.get().close().run();
        assertNull(host.pictures().get(id2.get()), "closing second same-callId scope must prune id2");
        assertNotNull(host.pictures().get(idOther.get()), "other callId scope must remain unaffected");
        assertNotNull(host.pictures().get(id1.get()));

        // 关闭另一个作用域:回收 idOther,只剩 convo 中的 id1
        otherScope.get().close().run();
        assertNull(host.pictures().get(idOther.get()), "closing other scope must prune idOther");
        assertNotNull(host.pictures().get(id1.get()));
        assertEquals(1, host.pictures().size());
    }

    @Test
    void abandonThrowingStillClosesScopeAndReleasesPictures() throws Exception {
        // 1) CompanionToolPort 层:验证先 closeScope 后 tool.abandon(),即使 onAbandon 抛异常
        List<String> order = new ArrayList<>();
        AtomicBoolean scopeClosed = new AtomicBoolean();
        ToolAnchor baseAnchor = new ToolAnchor() {
            @Override public UUID entityUuid() { return HER; }
            @Override public NoteBook notes() { return null; }
            @Override public SkillRegistry skills() { return null; }
            @Override public CompletableFuture<String> searchApi(String q, int m) { return null; }
            @Override public CompletableFuture<Reply> listContacts() { return null; }
            @Override public CompletableFuture<Reply> readMessages(String c, Long b, int l) { return null; }
            @Override public CompletableFuture<Reply> sendMessage(String t, String m, boolean e) { return null; }
            @Override public CompletableFuture<KeptPicture> keepPicture(Picture p) { return null; }
            @Override public CompletableFuture<SceneReply> scene(SceneRequest r) { return null; }
            @Override public QuestionDesk questions() { return null; }
            @Override public boolean channelVisit() { return false; }
            @Override
            public Scoped forCall(String callId) {
                return new Scoped(this, () -> {
                    scopeClosed.set(true);
                    order.add("close");
                });
            }
        };
        MutableToolBook portTools = new MutableToolBook();
        portTools.put(new FunctionalTool("ThrowAbandon", true, true, call ->
                call.onAbandon(() -> {
                    order.add("abandon");
                    throw new RuntimeException("abandon boom");
                })));
        ProgramHost noPrograms = new ProgramHost() {
            @Override public void run(UUID c, String id, String code, String desc, Runnable a, Consumer<Program.Outcome> d) {}
            @Override public void cutOff(UUID c, String id, boolean s) {}
            @Override public void stopBody(UUID c) {}
            @Override public void lost() {}
        };
        CompanionToolPort port = new CompanionToolPort(HER, () -> baseAnchor, noPrograms, portTools, (p, d, o) -> {});
        port.run(List.of(new LlmToolCall("p-1", "ThrowAbandon", "{}")), new ToolPort.Sink() {
            @Override public void started(LlmToolCall call) {}
            @Override public void finished(LlmToolCall call, String resultJson) {}
            @Override public void settled() {}
        });

        RuntimeException portThrown = assertThrows(RuntimeException.class, () -> port.cancel(false));
        assertEquals("abandon boom", portThrown.getMessage());
        assertTrue(scopeClosed.get());
        assertEquals(List.of("close", "abandon"), order);

        // 2) LoopHost 层:验证 onAbandon 抛异常后作用域已关闭且图片已释放回收
        Picture toolPic = jpeg(9, 9);
        AtomicReference<String> picId = new AtomicReference<>();
        CompletableFuture<Void> ready = new CompletableFuture<>();
        toolBook.put(new FunctionalTool("ThrowAbandonCam", true, true, call -> {
            KeptPicture kept = keepNow(call, toolPic);
            picId.set(kept.ref().id());
            call.onAbandon(() -> {
                throw new RuntimeException("host abandon boom");
            });
            ready.complete(null);
        }));

        model.call("call-ab", "ThrowAbandonCam");
        host.submitPrompt("等待后中断");
        until("abandon cam kept picture", ready::isDone);
        assertNotNull(host.pictures().get(picId.get()));

        RuntimeException hostThrown = assertThrows(RuntimeException.class, () -> host.abort());
        assertEquals("host abandon boom", hostThrown.getMessage());
        assertNull(host.pictures().get(picId.get()), "picture must be released even when onAbandon throws");
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());
    }

    @Test
    void disposeClearsAllActiveScopesPendingPicturesAndCache() throws Exception {
        AtomicBoolean holdPut = new AtomicBoolean();
        CompletableFuture<JsonPrimitive> holdPutId = new CompletableFuture<>();
        intercepted.onRequest = (req, s) -> {
            if (holdPut.get() && SeatMethods.PICTURE_PUT.equals(req.method())) {
                holdPutId.complete(req.id());
                return;
            }
            s.server.receive(req);
        };

        Picture activePic = jpeg(6, 6);
        AtomicReference<String> activeId = new AtomicReference<>();
        AtomicReference<ToolCall> activeCall = new AtomicReference<>();
        CompletableFuture<Void> activeReady = new CompletableFuture<>();
        toolBook.put(new FunctionalTool("HoldScope", true, false, call -> {
            activeCall.set(call);
            KeptPicture kept = keepNow(call, activePic);
            activeId.set(kept.ref().id());
            activeReady.complete(null);
        }));

        model.call("call-disp", "HoldScope");
        host.submitPrompt("占住作用域");
        until("active scope holding picture", activeReady::isDone);
        assertNotNull(host.pictures().get(activeId.get()));

        // 再发起一张上传中的图片,随后立即 dispose
        holdPut.set(true);
        CompletableFuture<KeptPicture> inFlightKeep = activeCall.get().ctx().keepPicture(jpeg(5, 5));
        until("putPicture in flight before dispose", holdPutId::isDone);
        JsonPrimitive putId = holdPutId.getNow(null);

        host.dispose();
        assertNull(host.pictures().get(activeId.get()));
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());

        // dispose 后放行滞后 ACK 与再次调用 keepPicture 均不得复活缓存
        intercepted.client.receive(RpcMessage.Response.ok(putId, new JsonObject()));
        until("in-flight keep completed after dispose", inFlightKeep::isDone);
        assertTrue(inFlightKeep.isCompletedExceptionally());

        CompletableFuture<KeptPicture> afterDisposeKeep = activeCall.get().ctx().keepPicture(jpeg(4, 4));
        until("after-dispose keep completed", afterDisposeKeep::isDone);
        assertTrue(afterDisposeKeep.isCompletedExceptionally());

        drainMain();
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());
    }

    @Test
    void disposeStillClearsPicturesWhenAbandonThrows() throws Exception {
        Picture toolPic = jpeg(8, 8);
        AtomicReference<String> picId = new AtomicReference<>();
        CompletableFuture<Void> ready = new CompletableFuture<>();
        toolBook.put(new FunctionalTool("DisposeThrowCam", true, true, call -> {
            KeptPicture kept = keepNow(call, toolPic);
            picId.set(kept.ref().id());
            call.onAbandon(() -> {
                throw new RuntimeException("dispose abandon boom");
            });
            ready.complete(null);
        }));

        model.call("call-disp-throw", "DisposeThrowCam");
        host.submitPrompt("等待后销毁");
        until("dispose throw cam kept picture", ready::isDone);
        assertNotNull(host.pictures().get(picId.get()));

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> host.dispose());
        assertEquals("dispose abandon boom", thrown.getMessage());
        assertNull(host.pictures().get(picId.get()), "picture must be cleared even when onAbandon throws during dispose");
        assertEquals(0, host.pictures().size());
        assertEquals(0L, host.pictures().totalBytes());
    }
}
