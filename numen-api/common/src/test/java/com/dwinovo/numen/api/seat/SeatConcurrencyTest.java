package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.agent.llm.ConvoState;
import com.dwinovo.numen.api.agent.llm.Rows;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.contact.Contacts;
import com.dwinovo.numen.api.contact.Roster;
import com.dwinovo.numen.api.database.LegacySavedData;
import com.dwinovo.numen.api.db.Database;
import com.dwinovo.numen.api.db.Engine;
import com.dwinovo.numen.api.db.TestDb;
import com.dwinovo.numen.api.program.ProgramRunner;
import com.dwinovo.numen.api.records.StreamBook;
import com.dwinovo.numen.api.scene.SceneReply;
import com.dwinovo.numen.api.scene.SceneRequest;
import com.dwinovo.numen.api.social.Action;
import com.dwinovo.numen.api.task.Timers;
import com.dwinovo.numen.script.ScriptCall;
import com.google.gson.JsonObject;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure JVM concurrency and streaming tests for Seat, SeatConnection, and LegacyConversations. */
class SeatConcurrencyTest {

    private static final UUID STEVE = UUID.fromString("a0a0a0a0-0000-0000-0000-000000000001");
    private static final UUID ALEX = UUID.fromString("b1b1b1b1-0000-0000-0000-000000000002");
    private static final UUID HANA = UUID.fromString("d3d3d3d3-0000-0000-0000-000000000003");
    private static final UUID MOMO = UUID.fromString("c4c4c4c4-0000-0000-0000-000000000004");
    private static final UUID SESSION = UUID.fromString("00000000-0000-0000-0000-0000000000d1");

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition was not met in 10 seconds");
            }
            Thread.sleep(2);
        }
    }

    private static List<JsonObject> row(String said) {
        return new Rows.Writer("t").write(new ConvoState.Msg.User("<query>" + said + "</query>"));
    }

    private static Program.Outcome okOutcome(String message) {
        return new Program.Outcome("{\"success\":true,\"message\":\"" + message + "\"}",
                new ScriptCall.Ending(ScriptCall.Status.OK, null), List.of());
    }

    private static void writeRoster(Path dataFolder, UUID companion, UUID session) throws Exception {
        CompoundTag entry = new CompoundTag();
        entry.putString("name", "Momo");
        entry.putString("owner", STEVE.toString());
        entry.putString("dimension", "minecraft:overworld");
        entry.put("pos", new IntArrayTag(new int[] {1, 2, 3}));
        entry.putString("conversation", session.toString());
        CompoundTag companions = new CompoundTag();
        companions.put(companion.toString(), entry);
        CompoundTag data = new CompoundTag();
        data.put("companions", companions);
        CompoundTag root = new CompoundTag();
        root.put("data", data);
        Files.createDirectories(dataFolder);
        NbtIo.writeCompressed(root, dataFolder.resolve("numen_companions.dat").toFile());
    }

    /** Wraps StubSeatWorld so tests can toggle main-thread execution rejection. */
    private static final class ToggleRejectWorld implements SeatWorld {
        final StubSeatWorld delegate;
        final AtomicBoolean rejectRun = new AtomicBoolean(false);

        ToggleRejectWorld(StubSeatWorld delegate) {
            this.delegate = delegate;
        }

        @Override
        public Executor main() {
            return command -> {
                if (rejectRun.get()) {
                    throw new RejectedExecutionException("executor rejected");
                }
                delegate.main().execute(command);
            };
        }

        @Override
        public boolean mayOpen(UUID player, UUID companion) {
            return delegate.mayOpen(player, companion);
        }

        @Override
        public SeatState state(UUID companion) {
            return delegate.state(companion);
        }

        @Override
        public long gameTime() {
            return delegate.gameTime();
        }

        @Override
        public long dayTime() {
            return delegate.dayTime();
        }

        @Override
        public ProgramRunner programs() {
            return delegate.programs();
        }

        @Override
        public boolean owns(UUID companion, UUID person) {
            return delegate.owns(companion, person);
        }

        @Override
        public JsonObject catalog(UUID companion) {
            return delegate.catalog(companion);
        }

        @Override
        public Timers timers() {
            return delegate.timers();
        }

        @Override
        public Roster roster(Map<UUID, String> people) {
            return delegate.roster(people);
        }

        @Override
        public SceneReply scene(UUID companion, SceneRequest request) {
            return delegate.scene(companion, request);
        }

        @Override
        public Database database() {
            return delegate.database();
        }
    }

    @Test
    void seatRunReleasesRunningEntryAndFailsImmediatelyWhenMainExecutorRejects() throws Exception {
        StubSeatWorld stub = new StubSeatWorld(Engine.H2).createdBy(MOMO, STEVE);
        ToggleRejectWorld world = new ToggleRejectWorld(stub);
        ExecutorService threads = Executors.newCachedThreadPool();
        Seats seats = new Seats(world, threads);
        try {
            SeatPipe pipe = SeatPipe.connect(seats, STEVE, Runnable::run, threads);
            pipe.client().open(MOMO).get(10, TimeUnit.SECONDS);
            Seat seat = seats.seated(MOMO);
            SeatConnection conn = seats.connected(STEVE);

            world.rejectRun.set(true);
            assertThrows(RejectedExecutionException.class,
                    () -> seat.run(conn, "p1", 0, "return 1", "One"));
            assertTrue(stub.programs.runs.isEmpty());

            world.rejectRun.set(false);
            assertTrue(seat.run(conn, "p1", 0, "return 1", "One").isEmpty(),
                    "p1 must not be leaked in running after rejection");
            stub.programs.finish("p1", okOutcome("done"));
        } finally {
            seats.clear();
            stub.close();
            threads.shutdown();
        }
    }

    @Test
    void staleDetachDoesNotClearNewConnectionsOriginAndNotifiesOutsideLock() throws Exception {
        StubSeatWorld world = new StubSeatWorld(Engine.H2).createdBy(HANA, STEVE).createdBy(MOMO, STEVE);
        world.know(STEVE, "Steve");
        world.know(ALEX, "Alex");
        world.names.put(HANA, "Hana");
        world.names.put(MOMO, "Momo");
        ExecutorService threads = Executors.newCachedThreadPool();
        Seats seats = new Seats(world, threads);
        List<String> working = new CopyOnWriteArrayList<>();
        AtomicBoolean heldLockDuringNotify = new AtomicBoolean(false);
        AtomicReference<Seat> seatRef = new AtomicReference<>();
        try {
            SeatPipe steve1 = SeatPipe.connect(seats, STEVE, Runnable::run, threads);
            SeatPipe alex = SeatPipe.connect(seats, ALEX, Runnable::run, threads);
            alex.client().onWorking((companion, chat, on) -> {
                Seat current = seatRef.get();
                if (!on && current != null && Thread.holdsLock(current)) {
                    heldLockDuringNotify.set(true);
                }
                working.add(companion + " " + chat + " " + on);
            });

            Roster roster = world.roster(Map.of());
            String group = Contacts.createGroup(world.database(), roster, seats.notices(), STEVE.toString(), "Crew")
                    .get(10, TimeUnit.SECONDS);
            var invite = Contacts.request(world.database(), roster, seats.notices(), STEVE.toString(),
                    new Action.InviteToGroup(group, ALEX.toString())).get(10, TimeUnit.SECONDS).orElseThrow();
            Contacts.accept(world.database(), roster, seats.notices(), invite.id(), ALEX.toString())
                    .get(10, TimeUnit.SECONDS);
            Contacts.request(world.database(), roster, seats.notices(), STEVE.toString(),
                    new Action.BringCompanion(group, HANA.toString())).get(10, TimeUnit.SECONDS);
            Contacts.request(world.database(), roster, seats.notices(), STEVE.toString(),
                    new Action.BringCompanion(group, MOMO.toString())).get(10, TimeUnit.SECONDS);

            Opened firstOpened = steve1.client().open(MOMO).get(10, TimeUnit.SECONDS);
            steve1.client().open(HANA).get(10, TimeUnit.SECONDS);
            Seat seat = seats.seated(MOMO);
            seatRef.set(seat);
            SeatConnection firstConn = seats.connected(STEVE);

            steve1.client().sendMessage(HANA, Roster.groupId(group), "@Momo first", false).get(10, TimeUnit.SECONDS);
            await(() -> world.read(r -> HerQueue.snapshot(r, MOMO)).size() == 1);
            steve1.client().appendRows(MOMO, firstOpened.conversation().conversation(), row("woke1"), List.of(1L));
            await(() -> working.size() == 1);
            assertEquals(MOMO + " " + group + " true", working.get(0));

            // Replace connection directly so detach(firstConn) runs during attach handover.
            SeatConnection secondConn = new SeatConnection(seats, STEVE, msg -> { });
            seat.attach(secondConn).get(10, TimeUnit.SECONDS);
            await(() -> working.size() == 2);
            assertEquals(MOMO + " " + group + " false", working.get(1));
            assertFalse(heldLockDuringNotify.get(), "working(false) must not run while holding the Seat lock");

            // Second connection consumes a new waking message and sets its own origin.
            steve1.client().sendMessage(HANA, Roster.groupId(group), "@Momo second", false).get(10, TimeUnit.SECONDS);
            await(() -> world.read(r -> HerQueue.snapshot(r, MOMO)).size() == 1);
            long secondSeq = world.read(r -> HerQueue.snapshot(r, MOMO)).get(0).seq();
            seat.consume(secondConn, List.of(secondSeq));
            await(() -> working.size() == 3);
            assertEquals(MOMO + " " + group + " true", working.get(2));

            // Stale detach from the old connection must be ignored and keep the new origin intact.
            seat.detach(firstConn);
            assertEquals(3, working.size());

            seat.turnEnded();
            await(() -> working.size() == 4);
            assertEquals(MOMO + " " + group + " false", working.get(3));
        } finally {
            seats.clear();
            world.close();
            threads.shutdown();
        }
    }

    @Test
    void runEndedDoesNotThrowNpeWhenSeatIsConcurrentlyReleased() throws Exception {
        StubSeatWorld world = new StubSeatWorld(Engine.H2).createdBy(MOMO, STEVE);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        Executor handlers = task -> pool.execute(() -> {
            try {
                task.run();
            } catch (Throwable t) {
                uncaught.compareAndSet(null, t);
            }
        });
        Seats seats = new Seats(world, handlers);
        try {
            for (int round = 0; round < 60; round++) {
                SeatPipe pipe = SeatPipe.connect(seats, STEVE, Runnable::run, Runnable::run);
                pipe.client().open(MOMO).get(10, TimeUnit.SECONDS);
                SeatConnection conn = seats.connected(STEVE);
                CountDownLatch start = new CountDownLatch(1);
                CompletableFuture<Void> sender = CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 20; i++) {
                            pipe.client().runEnded(MOMO, i, "DONE", "");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, pool);
                CompletableFuture<Void> remover = CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        conn.release(MOMO);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, pool);
                start.countDown();
                CompletableFuture.allOf(sender, remover).get(10, TimeUnit.SECONDS);
                seats.left(STEVE);
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertNull(uncaught.get(), "concurrent runEnded + release must not throw");
        } finally {
            seats.clear();
            world.close();
            pool.shutdownNow();
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("mc")
    void legacyConversationsStreamsValidRowsAndSkipsCorruptLines(@TempDir Path dir) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Path data = dir.resolve("data");
        Path numen = dir.resolve("numen");
        writeRoster(data, MOMO, SESSION);

        Rows.Writer writer = new Rows.Writer("t");
        List<JsonObject> expected = new ArrayList<>();
        List<String> fileLines = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            List<JsonObject> written = writer.write(new ConvoState.Msg.User("<query>msg-" + i + "</query>"));
            expected.addAll(written);
            written.forEach(obj -> fileLines.add(obj.toString()));
            if (i % 20 == 0) {
                fileLines.add("");
                fileLines.add("   ");
                fileLines.add("{broken json");
                fileLines.add("[1, 2, 3]");
                fileLines.add("\"string\"");
                fileLines.add("42");
            }
        }
        Path sessionFile = numen.resolve("conversations").resolve(SESSION + ".jsonl");
        Files.createDirectories(sessionFile.getParent());
        Files.write(sessionFile, fileLines, StandardCharsets.UTF_8);

        try (TestDb db = new TestDb(Engine.H2, Files.createDirectories(dir.resolve("db")),
                StreamBook.schema(new LegacyConversations(new LegacySavedData(data), numen)))) {
            assertEquals(SESSION.toString(), db.read(r -> StreamBook.current(r, MOMO.toString())).orElseThrow());
            List<StreamBook.Row> imported = db.read(r -> HerRecord.drain(r, SESSION.toString(), 1));
            assertEquals(expected.stream().map(JsonObject::toString).toList(),
                    imported.stream().map(StreamBook.Row::body).toList());
            assertTrue(Files.exists(sessionFile));
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("mc")
    void legacyConversationsBatchesMoreThan256RowsAndSkipsCorruptLines(@TempDir Path dir) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Path data = dir.resolve("data");
        Path numen = dir.resolve("numen");
        writeRoster(data, MOMO, SESSION);

        Rows.Writer writer = new Rows.Writer("t");
        List<JsonObject> expected = new ArrayList<>();
        List<String> fileLines = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            List<JsonObject> written = writer.write(new ConvoState.Msg.User("<query>batch-msg-" + i + "</query>"));
            expected.addAll(written);
            written.forEach(obj -> fileLines.add(obj.toString()));
            if (i == 0 || i == 255 || i == 256 || i == 511 || i == 512) {
                fileLines.add("");
                fileLines.add("   ");
                fileLines.add("{broken json");
                fileLines.add("[1, 2, 3]");
                fileLines.add("\"string\"");
                fileLines.add("42");
            }
        }
        assertTrue(expected.size() > 512, "test must span multiple 256-row batches plus remainder");
        Path sessionFile = numen.resolve("conversations").resolve(SESSION + ".jsonl");
        Files.createDirectories(sessionFile.getParent());
        Files.write(sessionFile, fileLines, StandardCharsets.UTF_8);

        try (TestDb db = new TestDb(Engine.H2, Files.createDirectories(dir.resolve("db")),
                StreamBook.schema(new LegacyConversations(new LegacySavedData(data), numen)))) {
            assertEquals(SESSION.toString(), db.read(r -> StreamBook.current(r, MOMO.toString())).orElseThrow());
            List<StreamBook.Row> imported = db.read(r -> HerRecord.drain(r, SESSION.toString(), 1));
            assertEquals(expected.stream().map(JsonObject::toString).toList(),
                    imported.stream().map(StreamBook.Row::body).toList());
            assertTrue(Files.exists(sessionFile));
        }
    }
}
