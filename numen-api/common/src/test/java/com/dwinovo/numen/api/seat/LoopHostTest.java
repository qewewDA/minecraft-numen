package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.NumenIo;
import com.dwinovo.numen.api.agent.http.CancelToken;
import com.dwinovo.numen.api.agent.inbox.EventQueue;
import com.dwinovo.numen.api.agent.inbox.EventTypes;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.loop.Cause;
import com.dwinovo.numen.api.agent.loop.Hold;
import com.dwinovo.numen.api.agent.loop.ModelOutcome;
import com.dwinovo.numen.api.agent.loop.ModelPort;
import com.dwinovo.numen.api.agent.loop.ModelRequest;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.provider.Usage;
import com.dwinovo.numen.api.agent.tool.AskUserQuestionTool;
import com.dwinovo.numen.api.agent.tool.NumenTool;
import com.dwinovo.numen.api.agent.tool.ScriptTool;
import com.dwinovo.numen.api.agent.tool.ToolBook;
import com.dwinovo.numen.api.mind.Mind;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.mind.Bindings;
import com.dwinovo.numen.api.mind.LoopHost;
import com.dwinovo.numen.api.mind.Mount;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.script.ScriptCall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主人客户端上的大脑({@link LoopHost})经真的座位表({@link Seats})与进程内的管道({@link SeatPipe})坐在一只同伴的座位上:服务端那头是
 * 假的世界({@link StubSeatWorld}),大脑这头是产品里的那一份,模型是按事先排好的回复答的。线上的样子、认主人、续传、代数都真走一遍。
 */
class LoopHostTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID HER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    /** 按事先排好的回复答的"模型":记下每次收到的请求。 */
    private static final class Scripted implements Mind {
        final Deque<ModelOutcome> replies = new ArrayDeque<>();
        final List<ModelRequest> asked = new ArrayList<>();
        final List<EntryId> profiles = new ArrayList<>();
        /** 下一次被问到时先流出来的一段思考;没有是 null。 */
        private String thought;

        Scripted say(String text) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn(text, List.of(), null), Usage.ZERO));
            return this;
        }

        /** 下一次被问到时先流出一段思考,回的却是空的:她这一轮没有要说的。 */
        Scripted thinkAndSayNothing(String thought) {
            this.thought = thought;
            return say("");
        }

        Scripted ask(String id, String args) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn("", List.of(new LlmToolCall(id,
                    AskUserQuestionTool.NAME, args)), null), Usage.ZERO));
            return this;
        }

        Scripted call(String id, String tool) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn("", List.of(new LlmToolCall(id, tool, "{}")), null), Usage.ZERO));
            return this;
        }

        Scripted program(String id, String code) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn("", List.of(new LlmToolCall(id, new ScriptTool().name(),
                    "{\"code\":\"" + code + "\",\"description\":\"Run it\"}")), null), Usage.ZERO));
            return this;
        }

        Scripted backgroundProgram(String id, String code) {
            replies.add(new ModelOutcome.Answered(new AssistantTurn("", List.of(new LlmToolCall(id, new ScriptTool().name(),
                    ScriptTool.backgroundArgs(code, "Run it").toString())), null), Usage.ZERO));
            return this;
        }

        @Override
        public Cause unavailable(com.dwinovo.numen.api.library.EntryId provider) {
            return null;
        }

        /** 这个"模型"绑的端点:缺省不收图。 */
        LlmEndpoint endpoint = LlmEndpoint.unresolved("");
        /** 设为 true 时,模型收到请求后先挂着不答,等用例调用 {@link #finish(int)}。 */
        volatile boolean hold;
        final List<Consumer<ModelOutcome>> pendingDone = new java.util.concurrent.CopyOnWriteArrayList<>();

        void finish(int index) {
            pendingDone.get(index).accept(replies.poll());
        }

        @Override
        public LlmEndpoint endpoint(com.dwinovo.numen.api.library.EntryId provider) {
            return endpoint;
        }

        @Override
        public void ask(com.dwinovo.numen.api.library.EntryId provider, UUID companion, ModelRequest request, CancelToken cancel,
                        Consumer<ModelPort.Delta> onDelta, Consumer<ModelOutcome> onDone) {
            profiles.add(provider);
            asked.add(request);
            if (thought != null) {
                onDelta.accept(new ModelPort.Delta("", thought));
                thought = null;
            }
            if (hold) {
                pendingDone.add(onDone);
                return;
            }
            onDone.accept(replies.poll());
        }
    }

    /** 一个结果带图的工具。 */
    private record Camera() implements NumenTool {
        @Override
        public String name() {
            return "Camera";
        }

        @Override
        public String description() {
            return "camera";
        }

        @Override
        public java.util.Map<String, Object> parameterSchema() {
            return java.util.Map.of("type", "object");
        }

        @Override
        public boolean returnsPictures() {
            return true;
        }

        @Override
        public void invoke(com.dwinovo.numen.api.agent.tool.ToolCall call) {
            call.ctx().keepPicture(FILM.get()).whenComplete((kept, failed) -> call.complete(failed != null
                    ? com.dwinovo.numen.api.agent.llm.ToolOutcome.failure(failed.toString())
                    : com.dwinovo.numen.api.agent.llm.ToolOutcome.success("shot", List.of(kept))));
        }
    }

    /** 一张这么大的 JPEG。 */
    private static com.dwinovo.numen.api.agent.provider.Picture jpeg(int width, int height) {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB),
                    "jpeg", bytes);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return new com.dwinovo.numen.api.agent.provider.Picture("image/jpeg", bytes.toByteArray());
    }

    /** {@link Camera} 平常拍到的图。 */
    private static final com.dwinovo.numen.api.agent.provider.Picture SHOT = jpeg(16, 10);
    /** {@link Camera} 这一次拍到的图;用例要她拍别的就换掉它。 */
    private static final java.util.concurrent.atomic.AtomicReference<com.dwinovo.numen.api.agent.provider.Picture> FILM =
            new java.util.concurrent.atomic.AtomicReference<>(SHOT);

    private static final ToolBook SCRIPT_ONLY = new ToolBook() {
        private final NumenTool script = new ScriptTool();
        private final NumenTool ask = new AskUserQuestionTool();
        private final NumenTool camera = new Camera();

        @Override
        public List<NumenTool> all() {
            return List.of(script, ask, camera);
        }

        @Override
        public NumenTool resolve(String name) {
            return script.name().equals(name) ? script : ask.name().equals(name) ? ask
                    : camera.name().equals(name) ? camera : null;
        }
    };

    @TempDir
    Path dir;

    private static final java.util.concurrent.Executor THREADS = java.util.concurrent.Executors.newCachedThreadPool();

    /** 大脑的线程(客户端主线程):座位上来的回调都排在这里,用例在 {@link #until} 里一刻一刻地做。 */
    private final java.util.Queue<Runnable> clientMain = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private StubSeatWorld world;
    private Seats seats;
    private SeatPipe pipe;
    private Scripted model;
    private LoopHost host;
    private LibraryHub hub;

    @BeforeEach
    void seat() throws Exception {
        resetWithPolicy(null);
    }

    private void resetWithPolicy(String policy) throws Exception {
        if (host != null) host.dispose();
        if (policy != null) {
            java.nio.file.Files.createDirectories(dir.resolve("her"));
            java.nio.file.Files.writeString(dir.resolve("her/model-policy.json"), policy);
        }
        FILM.set(SHOT);
        world = new StubSeatWorld().createdBy(HER, OWNER);
        seats = new Seats(world, THREADS);
        pipe = SeatPipe.connect(seats, OWNER, clientMain::add, THREADS);
        model = new Scripted();
        Io io = NumenIo.inline("test");
        Home home = new Home(dir.resolve("her"), io);
        Home library = new Home(dir.resolve("library"), io);
        hub = LibraryHub.local(library, Switches.inMemory(), List.of(), Set.of());
        host = new LoopHost(new LoopHost.Parts(HER, OWNER, home, clientMain::add, pipe.client(), model, SCRIPT_ONLY,
                () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "a test persona",
                hub::library, id -> "主人", "test"));
        host.bind(com.dwinovo.numen.api.mind.Slot.PERSONA,
                new com.dwinovo.numen.api.library.EntryId("my", "test"));
        seats.bodyEntered(HER);
        Opened opened = pipe.client().open(HER).get(5, TimeUnit.SECONDS);
        host.attach(opened, Catalog.fromJson(pipe.client().catalog(HER).get(5, TimeUnit.SECONDS)));
    }

    /** 大脑一刻一刻地走,座位上来的回调在它的线程上做,直到条件成立;三秒还不成立就是没发生。 */
    private void until(String what, java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            for (Runnable task; (task = clientMain.poll()) != null; ) {
                task.run();
            }
            host.tick();
            Thread.sleep(5);
        }
        assertTrue(done.getAsBoolean(), what);
    }

    @Test
    void theOwnersWordsRunATurnThatCarriesHerStateReadAtTheStartOfTheRun() throws Exception {
        world.state = "<runtime_state><now/>she stands by the lake</runtime_state>";
        model.say("好的");

        host.submitPrompt("你好");
        until("the model was asked", () -> !model.asked.isEmpty());

        List<com.dwinovo.numen.api.agent.llm.ConvoState.Msg> messages = model.asked.get(0).messages();
        assertTrue(messages.get(messages.size() - 1).toString().contains("she stands by the lake"),
                "the request ends with the state the seat gave at the start of the run: " + messages.get(messages.size() - 1));
        assertTrue(model.asked.get(0).systemPrompt().contains("# Persona"), "the prompt is composed on the client");
    }

    @Test
    void aModelThatTakesNoImagesIsNotOfferedToolsWhoseResultsCarryPictures() throws Exception {
        model.say("好的");

        host.submitPrompt("你好");
        until("the model was asked", () -> !model.asked.isEmpty());

        assertEquals(List.of(new ScriptTool().name(), AskUserQuestionTool.NAME),
                model.asked.get(0).tools().stream().map(t -> t.name()).toList());
    }

    @Test
    void aModelThatTakesImagesIsOfferedThemAndTheRequestCarriesTheBrainsPictures() throws Exception {
        model.endpoint = new LlmEndpoint("p", "https://example.test", java.util.Map.of(), "k", "",
                new com.dwinovo.numen.api.agent.provider.ModelSpec("m",
                        com.dwinovo.numen.api.agent.catalog.ThinkingTable.AUTO_ONLY, true, true), 64_000,
                LlmEndpoint.unresolved("").compat(), com.dwinovo.numen.api.agent.provider.RequestOptions.NONE, 16_384,
                20_000);
        var picture = new com.dwinovo.numen.api.agent.provider.Picture("image/png", new byte[] {1});
        host.pictures().put("p1", picture);
        model.say("好的");

        host.submitPrompt("你好");
        until("the model was asked", () -> !model.asked.isEmpty());

        ModelRequest request = model.asked.get(0);
        assertEquals(List.of(new ScriptTool().name(), AskUserQuestionTool.NAME, "Camera"),
                request.tools().stream().map(t -> t.name()).toList());
        assertEquals(picture, request.pictures().get("p1"));
    }

    /** 她用 {@link Camera} 拍一张,交回那条工具结果。 */
    private String shoot() throws Exception {
        model.endpoint = new LlmEndpoint("p", "https://example.test", java.util.Map.of(), "k", "",
                new com.dwinovo.numen.api.agent.provider.ModelSpec("m",
                        com.dwinovo.numen.api.agent.catalog.ThinkingTable.AUTO_ONLY, true, true), 64_000,
                LlmEndpoint.unresolved("").compat(), com.dwinovo.numen.api.agent.provider.RequestOptions.NONE, 16_384,
                20_000);
        model.call("shot-1", "Camera").say("拍到了");

        host.submitPrompt("拍一张");
        until("the model saw the result", () -> model.asked.size() == 2);

        return model.asked.get(1).messages().stream()
                .filter(m -> m instanceof com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool)
                .map(m -> ((com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool) m).content()).findFirst().orElse("");
    }

    @Test
    void aPictureAToolKeepsIsInHerHandAndOnTheServerAndItsReferenceIsInTheResult() throws Exception {
        String result = shoot();

        var refs = com.dwinovo.numen.api.agent.llm.ToolOutcome.pictures(result);
        assertEquals(1, refs.size(), result);
        assertEquals("image/jpeg", refs.get(0).mediaType());
        assertArrayEquals(SHOT.data(), host.pictures().get(refs.get(0).id()).data());
        var stored = world.read(reads -> HerRecord.picture(reads, HER, refs.get(0).id())).orElseThrow();
        assertArrayEquals(SHOT.data(), stored.data());
        assertEquals(world.conversation(HER).toString(), stored.session(), "stored into the conversation she is writing");
        assertEquals("shot", com.dwinovo.numen.api.agent.llm.ToolOutcome.modelText(result), "within the limits: nothing to add");
    }

    @Test
    void aPictureTheOwnerAttachesIsStoredAndTheUserRowCarriesItsReference() throws Exception {
        model.endpoint = new LlmEndpoint("p", "https://example.test", java.util.Map.of(), "k", "",
                new com.dwinovo.numen.api.agent.provider.ModelSpec("m",
                        com.dwinovo.numen.api.agent.catalog.ThinkingTable.AUTO_ONLY, true, true), 64_000,
                LlmEndpoint.unresolved("").compat(), com.dwinovo.numen.api.agent.provider.RequestOptions.NONE, 16_384,
                20_000);
        var picture = jpeg(4, 4);
        model.say("看到了");

        var sent = host.submitPrompt("看这个", List.of(picture));
        until("the message reached the queue", sent::isDone);

        List<String> ids = sent.get(1, TimeUnit.SECONDS);
        assertEquals(1, ids.size());
        assertArrayEquals(picture.data(), host.pictures().get(ids.get(0)).data());
        var stored = world.read(reads -> HerRecord.picture(reads, HER, ids.get(0))).orElseThrow();
        assertArrayEquals(picture.data(), stored.data());
        assertEquals(world.conversation(HER).toString(), stored.session(), "stored into the conversation she is writing");

        until("the model was asked", () -> !model.asked.isEmpty());
        com.dwinovo.numen.api.agent.llm.ConvoState.Msg.User user = model.asked.get(0).messages().stream()
                .filter(com.dwinovo.numen.api.agent.llm.ConvoState.Msg.User.class::isInstance)
                .map(com.dwinovo.numen.api.agent.llm.ConvoState.Msg.User.class::cast)
                .findFirst().orElseThrow();
        assertEquals(List.of(new com.dwinovo.numen.api.agent.llm.PictureRef(ids.get(0), "image/jpeg")),
                user.pictures());
    }

    @Test
    void aPictureOverTheLimitIsShrunkAtTheDoorBeforeItIsKeptAndTheResultSaysSo() throws Exception {
        FILM.set(jpeg(com.dwinovo.numen.api.agent.llm.PictureGate.MAX_EDGE + 400, 120));

        String result = shoot();

        var refs = com.dwinovo.numen.api.agent.llm.ToolOutcome.pictures(result);
        assertEquals(1, refs.size(), result);
        byte[] stored = world.read(reads -> HerRecord.picture(reads, HER, refs.get(0).id())).orElseThrow().data();
        java.awt.image.BufferedImage sent = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(stored));
        assertEquals(com.dwinovo.numen.api.agent.llm.PictureGate.MAX_EDGE, sent.getWidth());
        assertEquals(99, sent.getHeight());
        assertArrayEquals(stored, host.pictures().get(refs.get(0).id()).data(), "what she sends is what was stored");
        assertEquals(refs.get(0).mediaType(), host.pictures().get(refs.get(0).id()).mediaType());
        assertEquals("shot\n[Picture: original 2320x120, shown at 1920x99.]",
                com.dwinovo.numen.api.agent.llm.ToolOutcome.modelText(result));
    }

    @Test
    void aTurnThatEndsWithNothingSaidTakesItsLiveThinkingOffTheOwnersScreen() throws Exception {
        List<com.dwinovo.numen.api.mind.Feed> fed = new ArrayList<>();
        com.dwinovo.numen.api.mind.FeedEncoder encoder = new com.dwinovo.numen.api.mind.FeedEncoder(host, fed::addAll);
        model.thinkAndSayNothing("nothing to add");

        host.submitPrompt("嗯");
        until("the run is over", () -> !model.asked.isEmpty() && host.status().phase() == null);
        encoder.flush();

        assertTrue(fed.contains(new com.dwinovo.numen.api.mind.Feed.Delta("", "nothing to add")), "her thinking streamed: " + fed);
        var view = new com.dwinovo.numen.api.client.agent.CompanionView(HER, host, event -> { });
        view.apply(fed);
        assertEquals("", view.liveReasoning(), "the turn is over, so nothing of it is still shown as being thought");
    }

    @Test
    void aWorldEventArrivesInHerInboxCarriedAsOneEntryWithItsQueueNumber() throws Exception {
        EventQueue.Entry gone = new EventQueue.Entry(EventTypes.GONE, "<event kind=\"gone\"/>", 5L, false);

        seats.publish(HER, gone);
        until("it arrived", () -> !host.inbox().entries().isEmpty());

        assertEquals(List.of("<event kind=\"gone\"/>"),
                host.inbox().entries().stream().map(EventQueue.Entry::text).toList());
        assertEquals(List.of(1L), host.inbox().entries().stream().map(EventQueue.Entry::seq).toList());
    }

    @Test
    void herDeathHaltsTheLoopBeforeTheEventIsHandedToHerAndRespawnThawsIt() throws Exception {
        seats.publish(HER, new EventQueue.Entry(EventTypes.DEATH, "You just died", 5L, true));
        until("she is held", () -> host.status().hold() == Hold.DEAD);
        assertTrue(model.asked.isEmpty(), "the urgent death note did not wake her into a request that would be thrown away");

        model.say("我回来了");
        seats.publish(HER, new EventQueue.Entry(EventTypes.RESPAWNED, "You respawned", 6L, true));
        until("she answered after the respawn", () -> model.asked.size() == 1);
        assertTrue(host.status().hold() != Hold.DEAD, "respawn thawed her: " + host.status());
    }

    /** 身体那头在跑的唯一一段程序的编号:工具口随机取的,和模型那次调用的编号不是一回事。 */
    private String onlyProgram() {
        return world.programs.running.keySet().iterator().next();
    }

    @Test
    void aProgramTheModelWritesRunsAtTheBodyAndItsReceiptComesBack() throws Exception {
        model.program("call-1", "return 1").say("挖好了");

        host.submitPrompt("挖个坑");
        until("the program reached the body", () -> world.programs.running.size() == 1);

        world.programs.finish(onlyProgram(), new Program.Outcome("{\"success\":true,\"message\":\"done\"}",
                new ScriptCall.Ending(ScriptCall.Status.OK, null), List.of(), 0, java.util.Map.of()));
        until("the receipt woke the second request", () -> model.asked.size() == 2);
    }

    @Test
    void aBackgroundProgramSettlesItsCallAtOnceKeepsHerBusyAndItsEndWakesHerAsAnEvent() throws Exception {
        model.backgroundProgram("call-1", "return 1").say("挖着呢").say("挖好了");

        host.submitPrompt("挖个坑");
        until("the model went on as soon as the server accepted", () -> model.asked.size() == 2);
        until("the run is over", () -> host.status().phase() == null);
        assertEquals(1, world.programs.running.size(), "the program is still running at the body");
        assertTrue(host.status().busy() && host.status().canInterrupt(), "a program in the background is not idle: "
                + host.status());

        world.programs.finish(onlyProgram(), new Program.Outcome("{\"success\":true,\"message\":\"dug it\"}",
                new ScriptCall.Ending(ScriptCall.Status.OK, null), List.of()));
        until("the receipt woke her as an event", () -> model.asked.size() == 3);
        assertTrue(model.asked.get(2).toString().contains("program_ended") && model.asked.get(2).toString().contains("dug it"),
                "the model read the receipt as an event: " + model.asked.get(2));
        assertTrue(!host.status().backgroundWork(), "nothing runs in the background any more");
    }

    @Test
    void aRunsStartAndEndAreReportedToTheServerOnce() throws Exception {
        List<String> heard = new java.util.concurrent.CopyOnWriteArrayList<>();
        var started = com.dwinovo.numen.api.entity.CompanionEvents.subscribe(com.dwinovo.numen.api.CompanionEvent.RUN_STARTED,
                e -> heard.add("started"));
        var ended = com.dwinovo.numen.api.entity.CompanionEvents.subscribe(com.dwinovo.numen.api.CompanionEvent.RUN_ENDED,
                e -> heard.add("ended " + e.outcome()));
        try {
            model.say("好的");

            host.submitPrompt("你好");

            until("the run was reported", () -> heard.size() >= 2);
            assertEquals(List.of("started", "ended DONE"), heard);
        } finally {
            started.close();
            ended.close();
        }
    }

    private static final String QUESTION = "{\"questions\":[{\"question\":\"Which furnace?\",\"header\":\"Furnace\","
            + "\"options\":[{\"label\":\"Blast\",\"description\":\"fast\"},{\"label\":\"Smoker\",\"description\":\"food\"}]}]}";

    @Test
    void aQuestionHangsUntilTheOwnerAnswersHerLineReadsWaitingAndTheAnswerIsTheCallsResult() throws Exception {
        model.ask("ask-1", QUESTION).say("好的");

        host.submitPrompt("烧点东西");
        until("the question is waiting for the owner", () -> host.questions().pending() != null);
        assertEquals(new com.dwinovo.numen.api.agent.loop.LoopStatus.Doing(
                com.dwinovo.numen.api.data.ModLanguageData.Keys.ACTIVITY_AWAITING_ANSWER, List.of()), host.activity());
        assertEquals(1, model.asked.size(), "she does not ask the model again while she waits");

        host.questions().pending().pick(0);
        until("the answer woke the next request", () -> model.asked.size() == 2);
        String result = model.asked.get(1).messages().stream()
                .filter(m -> m instanceof com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool)
                .map(m -> ((com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool) m).content()).findFirst().orElse("");
        assertTrue(com.dwinovo.numen.api.agent.llm.ToolOutcome.modelText(result).contains("\"Which furnace?\"=\"Blast\""),
                "the answer is in the call's result: " + result);
    }

    @Test
    void theStopButtonTakesAPendingQuestionDownThroughTheCutOffAndTheModelIsToldOfTheCutOffNotAnAnswer() throws Exception {
        model.ask("ask-2", QUESTION).say("好的");

        host.submitPrompt("烧点东西");
        until("the question is waiting for the owner", () -> host.questions().pending() != null);

        host.abort();
        assertEquals(null, host.questions().pending(), "the panel is gone");
        assertEquals(null, host.activity(), "she is no longer waiting");
        assertEquals(1, model.asked.size());
    }

    @Test
    void duringAChannelVisitAQuestionIsRefusedAndTheToolListStaysTheSame() throws Exception {
        model.ask("ask-3", QUESTION).say("好的");
        host.visiting(() -> true);

        host.submitPrompt("在吗");
        until("the refusal woke the next request", () -> model.asked.size() == 2);

        assertEquals(null, host.questions().pending(), "nothing is shown at the game");
        assertEquals(model.asked.get(0).tools().stream().map(t -> t.name()).toList(),
                model.asked.get(1).tools().stream().map(t -> t.name()).toList(), "the cached tool list is not touched");
        String result = model.asked.get(1).messages().stream()
                .filter(m -> m instanceof com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool)
                .map(m -> ((com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool) m).content()).findFirst().orElse("");
        assertTrue(com.dwinovo.numen.api.agent.llm.ToolOutcome.failed(result), result);
        assertTrue(result.contains("chat channel"), result);
    }

    /** 同一只同伴在另一台电脑上的大脑:家是另一个目录,经另一条连接坐上她的座位,读服务端上她的对话记录。 */
    private LoopHost anotherComputer() throws Exception {
        pipe.disconnect();   // 原来那台电脑断线,她的座位上没人了
        SeatPipe second = SeatPipe.connect(seats, OWNER, clientMain::add, THREADS);
        Io io = NumenIo.inline("test");
        LibraryHub hub = LibraryHub.local(new Home(dir.resolve("library2"), io), Switches.inMemory(), List.of(), Set.of());
        LoopHost fresh = new LoopHost(new LoopHost.Parts(HER, OWNER, new Home(dir.resolve("her2"), io), clientMain::add,
                second.client(), model, SCRIPT_ONLY, () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "a test persona",
                hub::library, id -> "主人", "test"));
        Opened opened = second.client().open(HER).get(5, TimeUnit.SECONDS);
        fresh.attach(opened, Catalog.fromJson(second.client().catalog(HER).get(5, TimeUnit.SECONDS)));
        return fresh;
    }

    @Test
    void herConversationLivesOnTheServerSoABrainOnAnotherComputerCarriesOnFromIt() throws Exception {
        model.say("好的").say("接着聊");
        host.submitPrompt("你好呀");
        until("the first turn is recorded on the server", () -> world.rows(HER).size() >= 2);

        LoopHost fresh = anotherComputer();
        fresh.submitPrompt("还记得我吗");
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (model.asked.size() < 2 && System.nanoTime() < deadline) {
            for (Runnable task; (task = clientMain.poll()) != null; ) {
                task.run();
            }
            fresh.tick();
            Thread.sleep(5);
        }

        assertEquals(2, model.asked.size(), "the second brain asked the model");
        String context = model.asked.get(1).messages().stream().map(Object::toString).reduce("", String::concat);
        assertTrue(context.contains("你好呀") && context.contains("好的"), "the earlier conversation came with the seat: " + context);
    }

    /** 一份本能的账,照服务端发出来的样子。 */
    private static EventQueue.Entry account(String reflex, long since, long ts) {
        java.util.Map<String, String> attrs = new java.util.LinkedHashMap<>();
        attrs.put("reflex", reflex);
        attrs.put("since", String.valueOf(since));
        attrs.put("seconds", "3");
        attrs.put("icon", "sword");
        com.dwinovo.numen.api.task.ActivityAttrs.put(attrs, com.dwinovo.numen.api.task.Activity.of("k.over"));
        return com.dwinovo.numen.api.event.NumenEvents.entry(0L, EventTypes.REFLEX, attrs, "Your body fought.", ts, false);
    }

    /** 记录里记下的各次独占开始的游戏刻,按行的先后。 */
    private List<Long> heldRows() {
        return world.rows(HER).stream()
                .map(row -> com.dwinovo.numen.api.agent.llm.Rows.attached(row, com.dwinovo.numen.api.agent.llm.Rows.BODY_HELD))
                .filter(java.util.Objects::nonNull).map(com.dwinovo.numen.api.task.BodyHold::markedSince).toList();
    }

    @Test
    void aHoldOfHerBodyTakesOneRowInTheRecordWhereTheRecordFirstLearnsOfIt() throws Exception {
        com.dwinovo.numen.api.task.BodyHold fight = new com.dwinovo.numen.api.task.BodyHold("mob_defense",
                "Your body is fighting.", com.dwinovo.numen.api.task.Activity.of("k.fighting"), 1200L);

        host.held(fight);
        host.held(fight);
        seats.publish(HER, account("mob_defense", 1200L, 5L));   // 这一次开始时就记过了
        seats.publish(HER, account("mlg", 1500L, 6L));           // 这一次短到这边没看见它开始:账到的时候记下
        until("both accounts arrived", () -> host.inbox().entries().size() == 2);
        until("the rows are on the server", () -> heldRows().size() >= 2);
        assertEquals(List.of(1200L, 1500L), heldRows());

        anotherComputer();   // 排着的两份账随座位又来一遍:记录里已经有它们的行

        assertEquals(List.of(1200L, 1500L), heldRows());
    }

    @Test
    void aGoalLivesInTheRecordSoTheNextBrainStillHasIt() throws Exception {
        host.setGoal(com.dwinovo.numen.api.agent.goal.GoalState.of("挖 64 个铁", 1_000L), "/goal 挖 64 个铁");
        model.say("好,这就去");
        until("the goal row is on the server", () -> world.rows(HER).stream().anyMatch(
                row -> com.dwinovo.numen.api.agent.llm.Rows.GOAL_STATUS.equals(row.has("attachment")
                        ? row.getAsJsonObject("attachment").get("type").getAsString() : "")));

        LoopHost fresh = anotherComputer();

        assertEquals("挖 64 个铁", fresh.goal().objective());
    }

    @Test
    void theOwnersWordsAreMarkedWithWhoSaidThemEvenWithASingleOwnerAndTheRowRecordsIt() throws Exception {
        model.say("好的");
        host.submitPrompt("你好呀");
        until("the first turn is recorded on the server", () -> world.rows(HER).size() >= 2);

        com.google.gson.JsonObject row = world.rows(HER).get(0);

        assertEquals("player@000000", row.get("from").getAsString());
        assertTrue(model.asked.get(0).messages().stream().anyMatch(m -> m.toString().contains("from=\"player@000000 (主人)\"")),
                "the model is told who is speaking");
    }

    /** 主人的库里写一份技能(命名空间 gt)。 */
    private static void skill(Path library, String name) throws java.io.IOException {
        Path at = java.nio.file.Files.createDirectories(library.resolve("skills").resolve("gt").resolve(name));
        java.nio.file.Files.writeString(at.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: about " + name
                + "\n---\n\n# " + name + "\n");
    }

    /** 另一只同伴的大脑,家在 {@code home},主人的库在 {@code library}(不坐座位)。 */
    private LoopHost brainAt(Path home, Path library) {
        Io io = NumenIo.inline("test");
        LibraryHub libraries = LibraryHub.local(new Home(library, io), Switches.inMemory(), List.of(), Set.of());
        return new LoopHost(new LoopHost.Parts(UUID.randomUUID(), OWNER, new Home(home, io), clientMain::add, pipe.client(),
                model, SCRIPT_ONLY, () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "a test persona",
                libraries::library, id -> "主人", "test"));
    }

    @Test
    void skillsNotChosenYetBecomeAllOfTheLibraryOnceAndANewSkillLaterDoesNotMountItself() throws Exception {
        Path library = dir.resolve("library-a");
        skill(library, "masonry");
        skill(library, "lumber");

        LoopHost first = brainAt(dir.resolve("her-a"), library);
        assertEquals(List.of(new EntryId("gt", "lumber"), new EntryId("gt", "masonry")), first.mounted(Mount.SKILLS),
                "never chosen: everything in the library at the moment her brain starts");
        assertTrue(java.nio.file.Files.readString(dir.resolve("her-a").resolve(Bindings.FILE)).contains("\"skills\""),
                "the choice is written down");

        skill(library, "fishing");
        LoopHost again = brainAt(dir.resolve("her-a"), library);
        assertEquals(List.of(new EntryId("gt", "lumber"), new EntryId("gt", "masonry")), again.mounted(Mount.SKILLS),
                "chosen once: a skill that came into the library afterwards is not mounted by itself");
    }

    @Test
    void skillsChosenEmptyStayEmpty() throws Exception {
        Path library = dir.resolve("library-b");
        skill(library, "masonry");
        java.nio.file.Files.createDirectories(dir.resolve("her-b"));
        java.nio.file.Files.writeString(dir.resolve("her-b").resolve(Bindings.FILE), "{\"v\": 2, \"skills\": []}");

        LoopHost her = brainAt(dir.resolve("her-b"), library);

        assertEquals(List.of(), her.mounted(Mount.SKILLS));
        assertEquals("", her.skills().formatList(), "she has no skill to list");
    }

    @Test
    void mountingTellsHerWhatCameAndWentAndHerSkillsAreTheMountedOnesTheLibraryHas() throws Exception {
        skill(dir.resolve("library"), "masonry");
        hub.library(Mount.SKILLS.kind()).reload();
        EntryId masonry = new EntryId("gt", "masonry");
        EntryId gone = new EntryId("gt", "gone");

        host.mount(Mount.SKILLS, List.of(masonry, gone));
        until("the notice reached her queue", () -> host.inbox().size() == 1);

        assertEquals(List.of("masonry"), host.skills().available().stream().map(s -> s.name()).toList(),
                "a mounted skill the library does not have is not on her list");
        String told = host.inbox().entries().get(host.inbox().entries().size() - 1).text();
        assertTrue(told.contains("You now also have: masonry, gt:gone."), told);

        host.mount(Mount.SKILLS, List.of(gone));
        until("the second notice reached her queue", () -> host.inbox().size() == 2);
        told = host.inbox().entries().get(host.inbox().entries().size() - 1).text();
        assertTrue(told.contains("You no longer have: masonry.") && !told.contains("You now also have"), told);
        assertEquals(List.of(gone), host.mounted(Mount.SKILLS), "the missing one stays on her list");
    }

    private void enableImages() {
        model.endpoint = new LlmEndpoint("p", "https://example.test", java.util.Map.of(), "k", "",
                new com.dwinovo.numen.api.agent.provider.ModelSpec("m",
                        com.dwinovo.numen.api.agent.catalog.ThinkingTable.AUTO_ONLY, true, true), 64_000,
                LlmEndpoint.unresolved("").compat(), com.dwinovo.numen.api.agent.provider.RequestOptions.NONE, 16_384,
                20_000);
    }

    @Test
    void clearingContextPrunesOldPicturesWhileKeepingQueuedPictures() throws Exception {
        enableImages();
        var pic1 = jpeg(4, 4);
        var pic2 = jpeg(5, 5);
        var pic3 = jpeg(6, 6);

        model.say("第一张看到了");
        var s1 = host.submitPrompt("第一张", List.of(pic1));
        until("first prompt queued", s1::isDone);
        String id1 = s1.get(1, TimeUnit.SECONDS).get(0);
        until("first turn finished", () -> model.asked.size() == 1 && host.status().phase() == null);

        model.hold = true;
        model.say("第二张看到了");
        var s2 = host.submitPrompt("第二张", List.of(pic2));
        until("second prompt queued", s2::isDone);
        String id2 = s2.get(1, TimeUnit.SECONDS).get(0);
        until("second turn in flight", () -> model.asked.size() == 2);
        assertArrayEquals(pic1.data(), host.pictures().get(id1).data());
        assertArrayEquals(pic2.data(), host.pictures().get(id2).data());

        assertNull(host.requestClearContext());
        var s3 = host.submitPrompt("清空后第三张", List.of(pic3));
        until("third prompt queued", s3::isDone);
        String id3 = s3.get(1, TimeUnit.SECONDS).get(0);
        until("third picture is in inbox", () -> host.inbox().entries().stream()
                .anyMatch(e -> e.pictures().stream().anyMatch(r -> r.id().equals(id3))));

        model.hold = false;
        model.say("第三张看到了");
        model.finish(0);
        until("third turn started after clear", () -> model.asked.size() == 3);

        assertNull(host.pictures().get(id1), "picture from cleared history should be pruned");
        assertNull(host.pictures().get(id2), "picture from cleared turn should be pruned");
        assertArrayEquals(pic3.data(), host.pictures().get(id3).data(), "picture queued across clear must be kept");
    }

    @Test
    void inFlightRequestSnapshotKeepsPictureBytesAfterClearAndDispose() throws Exception {
        enableImages();
        var pic1 = jpeg(4, 4);
        var pic2 = jpeg(5, 5);

        model.say("看到了");
        var s1 = host.submitPrompt("第一张", List.of(pic1));
        until("first prompt queued", s1::isDone);
        String id1 = s1.get(1, TimeUnit.SECONDS).get(0);
        until("first turn idle", () -> model.asked.size() == 1 && host.status().phase() == null);
        var snapBeforeClear = model.asked.get(0).pictures();

        assertNull(host.wipeMemory());
        until("old picture pruned by wipeMemory", () -> host.pictures().get(id1) == null);
        assertArrayEquals(pic1.data(), snapBeforeClear.get(id1).data(), "snapshot stays intact after CLEAR");

        model.hold = true;
        model.say("第二张");
        var s2 = host.submitPrompt("第二张", List.of(pic2));
        until("second prompt queued", s2::isDone);
        String id2 = s2.get(1, TimeUnit.SECONDS).get(0);
        until("second request in flight", () -> model.asked.size() == 2);
        var snapInFlight = model.asked.get(1).pictures();

        host.dispose();
        assertNull(host.pictures().get(id2), "dispose clears cache");
        assertEquals(0, host.pictures().size());
        assertArrayEquals(pic2.data(), snapInFlight.get(id2).data(), "in-flight snapshot stays intact after dispose");
    }

    @Test
    void abortClearsQueuedPictures() throws Exception {
        enableImages();
        var pic = jpeg(4, 4);

        model.hold = true;
        model.say("busy");
        host.submitPrompt("先忙着");
        until("first request in flight", () -> model.asked.size() == 1);

        var sent = host.submitPrompt("排队的图", List.of(pic));
        until("queued prompt sent", sent::isDone);
        String id = sent.get(1, TimeUnit.SECONDS).get(0);
        until("queued picture is in inbox", () -> host.inbox().entries().stream()
                .anyMatch(e -> e.pictures().stream().anyMatch(r -> r.id().equals(id))));
        assertArrayEquals(pic.data(), host.pictures().get(id).data());

        host.abort();
        until("abort clears queued picture from cache", () -> host.pictures().get(id) == null);
        assertEquals(0, host.pictures().size());
    }

    @Test
    void failedMultiPicturePromptReleasesOrphanFromEarlierPicture() throws Exception {
        enableImages();
        var good = jpeg(4, 4);
        var bad = new com.dwinovo.numen.api.agent.provider.Picture("image/png", new byte[0]);

        var sent = host.submitPrompt("两张图", List.of(good, bad));
        until("prompt completed", sent::isDone);

        assertTrue(sent.isCompletedExceptionally(), "invalid second picture must fail the prompt");
        assertEquals(0, host.pictures().size(), "orphan from first picture must be released");
        assertEquals(0L, host.pictures().totalBytes());
        assertTrue(host.inbox().entries().isEmpty(), "failed prompt must not be queued");
    }

    private static final class InterceptedSeat {
        final SeatClient client;
        final SeatConnection server;
        final java.util.concurrent.atomic.AtomicBoolean holdEvents = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.Queue<com.dwinovo.numen.mcp.rpc.RpcMessage> heldEvents =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        volatile com.google.gson.JsonPrimitive holdReplyTo;
        final java.util.concurrent.CompletableFuture<com.dwinovo.numen.mcp.rpc.RpcMessage.Response> heldReply =
                new java.util.concurrent.CompletableFuture<>();
        volatile java.util.function.BiConsumer<com.dwinovo.numen.mcp.rpc.RpcMessage.Request, InterceptedSeat> onRequest;
        volatile java.util.function.BiConsumer<com.dwinovo.numen.mcp.rpc.RpcMessage, InterceptedSeat> onFromServer;

        InterceptedSeat(Seats seats, UUID owner, java.util.Queue<Runnable> main) {
            SeatClient[] holder = new SeatClient[1];
            this.server = seats.connectionOf(owner, message -> {
                var hook = onFromServer;
                if (hook != null) {
                    hook.accept(message, this);
                }
                if (holdReplyTo != null && message instanceof com.dwinovo.numen.mcp.rpc.RpcMessage.Response response
                        && holdReplyTo.equals(response.id())) {
                    heldReply.complete(response);
                    return;
                }
                if (holdEvents.get()
                        && message instanceof com.dwinovo.numen.mcp.rpc.RpcMessage.Notification n
                        && SeatMethods.EVENTS_NEW.equals(n.method())) {
                    heldEvents.add(message);
                    return;
                }
                holder[0].receive(message);
            });
            SeatClient created = new SeatClient(main::add, THREADS, message -> {
                if (message instanceof com.dwinovo.numen.mcp.rpc.RpcMessage.Request req) {
                    var hook = onRequest;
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

        void releaseEvents() {
            holdEvents.set(false);
            for (com.dwinovo.numen.mcp.rpc.RpcMessage msg; (msg = heldEvents.poll()) != null; ) {
                client.receive(msg);
            }
        }
    }

    private LoopHost newHostWithSeat(SeatClient seatClient, String name) {
        Io io = NumenIo.inline("test");
        Home home = new Home(dir.resolve(name), io);
        Home library = new Home(dir.resolve(name + "-lib"), io);
        LibraryHub localHub = LibraryHub.local(library, Switches.inMemory(), List.of(), Set.of());
        return new LoopHost(new LoopHost.Parts(HER, OWNER, home, clientMain::add, seatClient, model, SCRIPT_ONLY,
                () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "a test persona",
                localHub::library, id -> "主人", "test"));
    }

    private void drainMain() {
        for (Runnable task; (task = clientMain.poll()) != null; ) {
            task.run();
        }
    }

    @Test
    void disposingWhilePromptPictureUploadIsInFlightPreventsCacheRevivalAndDispatch() throws Exception {
        enableImages();
        var putStarted = new java.util.concurrent.CompletableFuture<com.google.gson.JsonPrimitive>();
        host.dispose();
        pipe.disconnect();

        InterceptedSeat intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.PICTURE_PUT.equals(req.method())) {
                putStarted.complete(req.id());
                return;
            }
            s.server.receive(req);
        };

        LoopHost local = newHostWithSeat(intercepted.client, "her-dispose-upload");
        Opened opened = intercepted.client.open(HER).get(5, TimeUnit.SECONDS);
        local.attach(opened, Catalog.fromJson(intercepted.client.catalog(HER).get(5, TimeUnit.SECONDS)));

        var sent = local.submitPrompt("延迟上传", List.of(jpeg(4, 4)));
        var putId = putStarted.get(3, TimeUnit.SECONDS);

        local.dispose();
        intercepted.client.receive(com.dwinovo.numen.mcp.rpc.RpcMessage.Response.ok(putId, new com.google.gson.JsonObject()));

        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!sent.isDone() && System.nanoTime() < deadline) {
            drainMain();
            Thread.sleep(5);
        }
        drainMain();

        assertTrue(sent.isCompletedExceptionally(), "prompt upload completed after dispose must fail");
        assertEquals(0, local.pictures().size(), "dispose must prevent upload callback from reviving picture cache");
        assertEquals(0L, local.pictures().totalBytes());
        assertTrue(local.inbox().entries().isEmpty(), "dispose must prevent prompt delivery");
    }

    @Test
    void disposingWhileRestoringPicturesPreventsCacheRevival() throws Exception {
        enableImages();
        model.say("记住了");
        var stored = host.submitPrompt("存一张图", List.of(jpeg(4, 4)));
        until("stored prompt queued", stored::isDone);
        until("stored prompt reached server", () -> !world.rows(HER).isEmpty());
        Opened openedWithPic = pipe.client().open(HER).get(5, TimeUnit.SECONDS);
        host.dispose();
        pipe.disconnect();

        var fetchStarted = new java.util.concurrent.CompletableFuture<com.google.gson.JsonPrimitive>();
        InterceptedSeat intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.PICTURE_GET.equals(req.method())) {
                fetchStarted.complete(req.id());
                return;
            }
            s.server.receive(req);
        };

        LoopHost local = newHostWithSeat(intercepted.client, "her-dispose-restore");
        var restoring = local.restorePictures(openedWithPic);
        var getId = fetchStarted.get(3, TimeUnit.SECONDS);

        local.dispose();
        var pic = jpeg(4, 4);
        var ok = new com.google.gson.JsonObject();
        ok.addProperty("media", pic.mediaType());
        ok.addProperty("data", java.util.Base64.getEncoder().encodeToString(pic.data()));
        intercepted.client.receive(com.dwinovo.numen.mcp.rpc.RpcMessage.Response.ok(getId, ok));
        restoring.get(3, TimeUnit.SECONDS);
        drainMain();

        assertEquals(0, local.pictures().size(), "dispose must prevent picture restore callback from reviving cache");
        assertEquals(0L, local.pictures().totalBytes());
    }

    @Test
    void pushQueueSuccessAckBeforeSeatEventKeepsPromptPictureAndFailureReleasesIt() throws Exception {
        enableImages();
        host.dispose();
        pipe.disconnect();

        var failPush = new java.util.concurrent.atomic.AtomicBoolean(false);
        var pushAcked = new java.util.concurrent.atomic.AtomicInteger();
        var pushIds = java.util.concurrent.ConcurrentHashMap.<com.google.gson.JsonPrimitive>newKeySet();
        InterceptedSeat intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        intercepted.holdEvents.set(true);
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.QUEUE_PUSH.equals(req.method())) {
                if (failPush.get()) {
                    pushAcked.incrementAndGet();
                    s.client.receive(com.dwinovo.numen.mcp.rpc.RpcMessage.Response.failed(
                            req.id(), new com.dwinovo.numen.mcp.rpc.RpcError(
                                    com.dwinovo.numen.mcp.rpc.RpcError.INTERNAL_ERROR, "push failed")));
                    return;
                }
                pushIds.add(req.id());
            }
            s.server.receive(req);
        };
        intercepted.onFromServer = (msg, s) -> {
            if (msg instanceof com.dwinovo.numen.mcp.rpc.RpcMessage.Response r && pushIds.remove(r.id())) {
                pushAcked.incrementAndGet();
            }
        };

        LoopHost local = newHostWithSeat(intercepted.client, "her-push-ack");
        Opened opened = intercepted.client.open(HER).get(5, TimeUnit.SECONDS);
        local.attach(opened, Catalog.fromJson(intercepted.client.catalog(HER).get(5, TimeUnit.SECONDS)));

        var pic1 = jpeg(4, 4);
        model.say("收到");
        var sent1 = local.submitPrompt("先确认不回收", List.of(pic1));
        long deadline = System.nanoTime() + 3_000_000_000L;
        while ((!sent1.isDone() || pushAcked.get() < 1) && System.nanoTime() < deadline) {
            drainMain();
            local.tick();
            Thread.sleep(5);
        }
        drainMain();
        String id1 = sent1.get(1, TimeUnit.SECONDS).get(0);
        assertTrue(local.inbox().entries().isEmpty(), "seat event is still held back");

        // Trigger Halted -> prunePictures() before events/new arrives.
        local.abort();
        drainMain();
        local.tick();
        drainMain();
        assertArrayEquals(pic1.data(), local.pictures().get(id1).data(),
                "pushQueue success ACK before onSeatEvent must not unpin/prune active prompt picture");

        // Release the held seat event so the picture is confirmed into the queue, then abort to prune it.
        intercepted.releaseEvents();
        drainMain();
        assertTrue(local.inbox().entries().stream()
                .anyMatch(e -> e.pictures().stream().anyMatch(r -> r.id().equals(id1))));
        local.abort();
        deadline = System.nanoTime() + 3_000_000_000L;
        while (local.pictures().get(id1) != null && System.nanoTime() < deadline) {
            drainMain();
            local.tick();
            Thread.sleep(5);
        }
        assertNull(local.pictures().get(id1), "picture should be pruned once confirmed and dropped by abort");

        // Now verify failed pushQueue releases the prompt picture and prunes it.
        failPush.set(true);
        var pic2 = jpeg(5, 5);
        var sent2 = local.submitPrompt("发送失败应释放", List.of(pic2));
        deadline = System.nanoTime() + 3_000_000_000L;
        while ((!sent2.isDone() || pushAcked.get() < 2) && System.nanoTime() < deadline) {
            drainMain();
            local.tick();
            Thread.sleep(5);
        }
        assertTrue(sent2.isCompletedExceptionally(), "the composer must keep the failed draft");
        assertEquals(0, local.pictures().size(), "failed pushQueue must release and prune prompt picture");
        assertEquals(0L, local.pictures().totalBytes());
    }

    @Test
    void queuedEventConfirmsThePicturePromptEvenIfThePushReplyIsDelayed() throws Exception {
        enableImages();
        host.dispose();
        pipe.disconnect();
        InterceptedSeat intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.QUEUE_PUSH.equals(req.method())) s.holdReplyTo = req.id();
            s.server.receive(req);
        };
        host = newHostWithSeat(intercepted.client, "her-event-first");
        Opened opened = intercepted.client.open(HER).get(5, TimeUnit.SECONDS);
        host.attach(opened, Catalog.fromJson(intercepted.client.catalog(HER).get(5, TimeUnit.SECONDS)));
        model.say("收到");

        var picture = jpeg(4, 4);
        var sent = host.submitPrompt("delayed receipt", List.of(picture));
        until("event confirms the draft without the reply", () -> intercepted.heldReply.isDone() && sent.isDone());
        List<String> ids = sent.get(1, TimeUnit.SECONDS);
        intercepted.client.receive(intercepted.heldReply.join());
        until("one turn finished", () -> model.asked.size() == 1 && host.status().phase() == null);
        assertEquals(1, ids.size());
        assertArrayEquals(picture.data(), model.asked.get(0).pictures().get(ids.get(0)).data());
        assertTrue(host.inbox().entries().isEmpty());
    }

    @Test
    void uploadedPicturesDoNotConfirmTheDraftUntilTheServerAcceptsThePrompt() throws Exception {
        enableImages();
        host.dispose();
        pipe.disconnect();
        InterceptedSeat intercepted = new InterceptedSeat(seats, OWNER, clientMain);
        var pushes = new java.util.concurrent.ConcurrentLinkedQueue<com.dwinovo.numen.mcp.rpc.RpcMessage.Request>();
        intercepted.onRequest = (req, s) -> {
            if (SeatMethods.QUEUE_PUSH.equals(req.method())) pushes.add(req);
            else s.server.receive(req);
        };
        host = newHostWithSeat(intercepted.client, "her-delayed-push");
        Opened opened = intercepted.client.open(HER).get(5, TimeUnit.SECONDS);
        host.attach(opened, Catalog.fromJson(intercepted.client.catalog(HER).get(5, TimeUnit.SECONDS)));

        var sent = host.submitPrompt("still a draft", List.of(jpeg(4, 4), jpeg(5, 5)));
        until("pictures uploaded and one push sent", () -> !pushes.isEmpty());
        assertEquals(1, pushes.size());
        assertFalse(sent.isDone(), "upload alone is not a queue confirmation");
        assertEquals(2, host.pictures().size());

        var request = pushes.remove();
        intercepted.client.receive(com.dwinovo.numen.mcp.rpc.RpcMessage.Response.failed(request.id(),
                new com.dwinovo.numen.mcp.rpc.RpcError(com.dwinovo.numen.mcp.rpc.RpcError.INTERNAL_ERROR, "declined")));
        until("the rejection reached the composer", sent::isDone);
        assertTrue(sent.isCompletedExceptionally());
        assertEquals(0, host.pictures().size());
        assertTrue(host.inbox().entries().isEmpty());
        assertTrue(pushes.isEmpty(), "a rejected message must not be submitted again automatically");

        var interrupted = host.submitPrompt("disconnect", List.of(jpeg(4, 4)));
        until("next push is waiting", () -> !pushes.isEmpty());
        assertFalse(interrupted.isDone());
        host.dispose();
        assertTrue(interrupted.isCompletedExceptionally(), "do not leave the composer waiting after disposal");
        intercepted.client.close();
        drainMain();
        assertEquals(0, host.pictures().size());
    }

    @Test
    void policyAppliesToNewRequestsAndPersistsOnlyUsageNumbersAndDay() throws Exception {
        resetWithPolicy("{\"dailyTokens\": 10}");
        model.replies.add(new ModelOutcome.Answered(
                new AssistantTurn("ok", List.of(), null), new Usage(6, 3, 999, 1)));
        host.submitPrompt("private content");
        var ledger = dir.resolve("her/model-usage.json");
        until("first usage persisted", () -> java.nio.file.Files.isRegularFile(ledger));
        var usage = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(ledger)).getAsJsonObject();
        assertEquals(Set.of("v", "day", "spent"), usage.keySet());
        assertEquals(10, usage.get("spent").getAsLong());
        host.submitPrompt("next message");
        until("blocked on budget", () -> host.status().hold() == Hold.BLOCKED);
        assertEquals(1, model.asked.size());
        resetWithPolicy("{\"dailyTokens\": 10}");
        host.submitPrompt("still blocked");
        until("still blocked after reload", () -> host.status().hold() == Hold.BLOCKED);
        assertTrue(model.asked.isEmpty());
    }

    @Test
    void malformedBudgetIsNotTreatedAsUnlimited() throws Exception {
        resetWithPolicy("{\"dailyTokens\": -1}");
        host.submitPrompt("no request");
        until("blocked on malformed policy", () -> host.status().hold() == Hold.BLOCKED);
        assertTrue(model.asked.isEmpty());
    }

    @Test
    void routineProfileOnlyHandlesOrdinaryContinuation() throws Exception {
        resetWithPolicy("{\"routineProfile\":\"my:cheap\"}");
        EntryId primary = EntryId.mine("main");
        host.bind(com.dwinovo.numen.api.mind.Slot.PROVIDER, primary);
        model.say("received").say("done");
        host.submitPrompt("calculate");
        until("primary turn", () -> model.asked.size() == 1 && host.status().phase() == null);
        host.inbox().accept(new EventQueue.Entry(EventTypes.GOAL_DIRECTIVE,
                "continue planned work", System.currentTimeMillis(), true));
        host.tick();
        until("routine turn", () -> model.asked.size() == 2);
        assertEquals(List.of(primary, EntryId.mine("cheap")), model.profiles);
        assertEquals(com.dwinovo.numen.api.agent.llm.ThinkingBudget.CONTINUE, model.asked.get(1).budget());
    }

    @Test
    void routineProfileNeverReceivesDirectOwnerPrompts() throws Exception {
        resetWithPolicy("{\"routineProfile\":\"my:cheap\"}");
        EntryId primary = EntryId.mine("main");
        host.bind(com.dwinovo.numen.api.mind.Slot.PROVIDER, primary);
        model.say("understood");
        host.submitPrompt("new order");
        until("direct prompt", () -> !model.asked.isEmpty());
        assertEquals(List.of(primary), model.profiles);
        assertEquals(com.dwinovo.numen.api.agent.llm.ThinkingBudget.NORMAL, model.asked.get(0).budget());
    }

    @Test
    void successfulProgramReceiptUsesTheRoutineProfile() throws Exception {
        resetWithPolicy("{\"routineProfile\":\"my:cheap\"}");
        EntryId primary = EntryId.mine("main");
        host.bind(com.dwinovo.numen.api.mind.Slot.PROVIDER, primary);
        model.program("routine", "return 1").say("done");
        host.submitPrompt("calculate");
        until("the program reached the body", () -> world.programs.running.size() == 1);

        world.programs.finish(onlyProgram(), new Program.Outcome("{\"success\":true,\"message\":\"done\"}",
                new ScriptCall.Ending(ScriptCall.Status.OK, null), List.of(), 0, java.util.Map.of()));
        until("receipt triggers the next call", () -> model.asked.size() == 2);
        assertEquals(List.of(primary, EntryId.mine("cheap")), model.profiles);
        assertEquals(com.dwinovo.numen.api.agent.llm.ThinkingBudget.CONTINUE, model.asked.get(1).budget());
        assertTrue(model.asked.get(1).messages().stream().anyMatch(
                message -> message instanceof com.dwinovo.numen.api.agent.llm.ConvoState.Msg.Tool result
                        && result.toolCallId().equals("routine") && result.content().contains("done")));
    }

    @Test
    void preflightCountsTheRealPromptAndDoesNotSpendOrAsk() throws Exception {
        resetWithPolicy("{\"dailyTokens\":1,\"preflight\":true}");
        host.submitPrompt("请查看东门箱库存");
        until("blocked by estimated input", () -> host.status().hold() == Hold.FAILED);
        assertTrue(model.asked.isEmpty());
        assertTrue(host.modelBudget().estimatedInputTokens() > 1);
        assertEquals(0, host.modelBudget().dailyUsed());
        assertTrue(java.nio.file.Files.notExists(dir.resolve("her/model-usage.json")));
    }


    @Test
    void matchingNoteNamesAppearAfterTheFullIndexWithoutRetrievingBodies() throws Exception {
        host.notes().write("east-store", "东门箱里有铁锭", "project", "body-stays-private");
        model.say("first").say("second");
        host.submitPrompt("你好");
        until("first turn completed", () -> model.asked.size() == 1 && host.status().phase() == null);
        host.submitPrompt("请查东门箱的铁锭");
        until("related names", () -> model.asked.size() == 2);
        String messages = model.asked.get(1).messages().toString();
        assertTrue(messages.contains("Possibly related note names"));
        assertTrue(messages.contains("recall): east-store"));
        assertFalse(messages.contains("body-stays-private"));
    }

}
