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
import com.dwinovo.numen.api.mcp.server.ExternalHands;
import com.dwinovo.numen.api.mcp.server.McpChannels;
import com.dwinovo.numen.api.permission.ConsentDesk;
import com.dwinovo.numen.api.seat.SeatClient;
import com.dwinovo.numen.api.seat.SeatMethods;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.mcp.rpc.RpcMessage;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoopHandsTest {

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

    private static final class RecordingChannel implements McpChannels.Channel {
        final List<String> said = new ArrayList<>();
        final List<Long> asked = new ArrayList<>();
        final List<Long> cleared = new ArrayList<>();

        @Override
        public void said(UUID companion, String text) {
            said.add(text);
        }

        @Override
        public void ask(ConsentVenues.Offer offer) {
            asked.add(offer.id());
        }

        @Override
        public void clear(long id, ConsentDesk.Withdrawal why) {
            cleared.add(id);
        }
    }

    @TempDir
    Path dir;

    private LoopHost newHost(UUID companion, SeatClient seat, Queue<Runnable> main, int seq, AtomicBoolean throwOwner) {
        Io io = NumenIo.inline("test");
        Home home = new Home(dir.resolve("her-" + seq), io);
        Home library = new Home(dir.resolve("lib-" + seq), io);
        LibraryHub hub = LibraryHub.local(library, Switches.inMemory(), List.of(), Set.of());
        return new LoopHost(new LoopHost.Parts(companion, OWNER, home, main::add, seat, NO_OP_MIND, EMPTY_TOOLS,
                () -> false, () -> EventQueue.DEFAULT_LEVEL, bound -> "test",
                hub::library, id -> {
                    if (throwOwner.get()) {
                        throw new IllegalStateException("owner lookup failed");
                    }
                    return "owner";
                }, "test"));
    }

    private static void drain(Queue<Runnable> main) {
        for (Runnable task; (task = main.poll()) != null; ) {
            task.run();
        }
    }

    private static void seatLost(SeatClient client, UUID companion) {
        JsonObject params = new JsonObject();
        params.addProperty("companion", companion.toString());
        params.addProperty("reason", "replaced");
        client.receive(new RpcMessage.Notification(SeatMethods.SEAT_LOST, params));
    }

    @Test
    void rebuiltLoopHostClearsStaleVisitAndRebindsToNewHost() {
        Queue<Runnable> main = new ConcurrentLinkedQueue<>();
        SeatClient seat = new SeatClient(main::add, Runnable::run, msg -> { });
        AtomicInteger created = new AtomicInteger();
        AtomicBoolean throwOwner = new AtomicBoolean();
        ClientBrains brains = new ClientBrains(seat, main::add,
                id -> newHost(id, seat, main, created.incrementAndGet(), throwOwner));
        ConsentVenues venues = new ConsentVenues((c, id, d, note) -> { });
        LoopHands hands = new LoopHands(brains, main::add, () -> true, EMPTY_TOOLS,
                () -> List.of(new ExternalHands.Companion(HER, "Her")),
                new LoopHands.Actions() {
                    @Override
                    public boolean summon(String name) {
                        return false;
                    }

                    @Override
                    public boolean dismiss(UUID companion) {
                        return false;
                    }
                }, venues);

        brains.sit(Set.of(HER));
        LoopHost host1 = brains.get(HER);

        RecordingChannel channel1 = new RecordingChannel();
        CompletableFuture<Boolean> first = hands.hear(HER, "hello-1", channel1);
        drain(main);
        assertTrue(first.join());

        venues.show(new ConsentVenues.Offer(1L, HER, "Her", "break stone", List.of()));
        assertEquals(List.of(1L), channel1.asked);

        // 重建 LoopHost 后,先通过抛出确认旧来访已被清掉且失败的来访没有残留
        seatLost(seat, HER);
        drain(main);
        LoopHost host2 = brains.get(HER);
        assertTrue(host1 != host2);
        assertSame(host2, brains.get(HER));

        throwOwner.set(true);
        RecordingChannel failedChannel = new RecordingChannel();
        CompletableFuture<Boolean> failed = hands.hear(HER, "boom", failedChannel);
        drain(main);
        assertThrows(CompletionException.class, failed::join);

        venues.show(new ConsentVenues.Offer(2L, HER, "Her", "place stone", List.of()));
        assertEquals(List.of(1L), channel1.asked, "stale visit on host1 must be cleared after rebuild");
        assertTrue(failedChannel.asked.isEmpty(), "visit must be removed when submitPrompt throws");

        // 恢复正常后,新渠道应接在 host2 上
        throwOwner.set(false);
        RecordingChannel channel2 = new RecordingChannel();
        CompletableFuture<Boolean> second = hands.hear(HER, "hello-2", channel2);
        drain(main);
        assertTrue(second.join());

        venues.show(new ConsentVenues.Offer(3L, HER, "Her", "open chest", List.of()));
        assertEquals(List.of(1L), channel1.asked);
        assertEquals(List.of(3L), channel2.asked);
    }
}
