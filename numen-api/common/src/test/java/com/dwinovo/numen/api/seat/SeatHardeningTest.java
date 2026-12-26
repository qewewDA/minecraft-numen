package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.agent.inbox.EventQueue;
import com.dwinovo.numen.api.agent.inbox.EventTypes;
import com.dwinovo.numen.api.agent.llm.PictureGate;
import com.dwinovo.numen.api.agent.llm.Rows;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.agent.provider.Picture;
import com.dwinovo.numen.api.contact.Roster;
import com.dwinovo.numen.api.db.Database;
import com.dwinovo.numen.api.db.Engine;
import com.dwinovo.numen.api.db.TestDb;
import com.dwinovo.numen.api.program.ProgramRunner;
import com.dwinovo.numen.api.records.QueueBook;
import com.dwinovo.numen.api.scene.SceneReply;
import com.dwinovo.numen.api.scene.SceneRequest;
import com.dwinovo.numen.api.script.Modules;
import com.dwinovo.numen.api.task.Timers;
import com.dwinovo.numen.mcp.rpc.RpcException;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeatHardeningTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID HER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-0000000000c2");

    private static SeatEvent queueEvent(String type, String text) {
        return SeatEvent.of(HER, 1L, new EventQueue.Entry(type, text, 1_000_000L, false), 100L, 6000L);
    }

    private static final class DelegatingWorld implements SeatWorld {
        private final StubSeatWorld delegate;
        private final Executor main;
        private final ProgramRunner runner;

        DelegatingWorld(StubSeatWorld delegate, Executor main, ProgramRunner runner) {
            this.delegate = delegate;
            this.main = main;
            this.runner = runner;
        }

        @Override
        public Executor main() {
            return main;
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
            return runner;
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
    void openedSevenArgConstructorAndLegacyJsonDefaultQueueLastSeqToMinusOne() {
        ConversationOpened conversation = new ConversationOpened(UUID.randomUUID(), new Rows.Opening(List.of(), null, List.of()));
        Opened legacy = new Opened(3L, "v1", conversation, List.of(), List.of(), List.of(), 1);
        assertEquals(-1L, legacy.queueLastSeq());

        Opened current = new Opened(3L, "v1", conversation, List.of(), List.of(), List.of(), 1, 42L);
        JsonObject encoded = current.toJson();
        assertEquals(42L, encoded.get("queue_last_seq").getAsLong());
        assertEquals(42L, Opened.fromJson(encoded).queueLastSeq());

        JsonObject missing = encoded.deepCopy();
        missing.remove("queue_last_seq");
        assertEquals(-1L, Opened.fromJson(missing).queueLastSeq());

        JsonObject nonNumber = encoded.deepCopy();
        nonNumber.addProperty("queue_last_seq", "not-a-number");
        assertEquals(-1L, Opened.fromJson(nonNumber).queueLastSeq());

        JsonObject nullValue = encoded.deepCopy();
        nullValue.add("queue_last_seq", JsonNull.INSTANCE);
        assertEquals(-1L, Opened.fromJson(nullValue).queueLastSeq());
    }

    @Test
    void putPictureRejectsOversizedAndUnalignedBase64BeforeDecodingWhileAllowingValidPadding() {
        long maxEncodedLen = ((long) PictureGate.MAX_BYTES + 2L) / 3L * 4L;

        // Valid padded inputs (= and ==)
        assertDoesNotThrow(() -> SeatConnection.validateEncodedPictureSize(""));
        assertDoesNotThrow(() -> SeatConnection.validateEncodedPictureSize(Base64.getEncoder().encodeToString(new byte[] {1})));
        assertDoesNotThrow(() -> SeatConnection.validateEncodedPictureSize(Base64.getEncoder().encodeToString(new byte[] {1, 2})));

        // Exact limit passes (including valid = or == padding when MAX_BYTES % 3 != 0)
        String atLimit = Base64.getEncoder().encodeToString(new byte[PictureGate.MAX_BYTES]);
        assertDoesNotThrow(() -> SeatConnection.validateEncodedPictureSize(atLimit));

        // Limit + 1 byte is rejected before decode
        String overByOne = Base64.getEncoder().encodeToString(new byte[PictureGate.MAX_BYTES + 1]);
        assertThrows(RpcException.class, () -> SeatConnection.validateEncodedPictureSize(overByOne));

        // Giant encoded length is rejected in O(1)
        String huge = "A".repeat((int) maxEncodedLen + 4);
        assertThrows(RpcException.class, () -> SeatConnection.validateEncodedPictureSize(huge));

        // Unaligned base64 length is rejected
        assertThrows(RpcException.class, () -> SeatConnection.validateEncodedPictureSize("AAA"));
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void damagedQueueRowsAreSkippedBySnapshotAndEvictedByTrimWithoutQuotaThrashing(Engine engine, @TempDir Path dir)
            throws Exception {
        try (TestDb db = new TestDb(engine, dir, QueueBook.SCHEMA)) {
            assertEquals(0L, (long) db.read(r -> HerQueue.lastSeq(r, HER)));

            db.run(tx -> {
                QueueBook.push(tx, HER.toString(), EventTypes.SERVER_MESSAGE, "{broken-json");
                QueueBook.push(tx, HER.toString(), EventTypes.SERVER_MESSAGE, "123");
                HerQueue.push(tx, HER, queueEvent(EventTypes.SERVER_MESSAGE, "<event>good-before</event>"));
            });

            HerQueue.Snapshot snap = db.read(r -> HerQueue.readSnapshot(r, HER));
            assertTrue(snap.hadDamagedRows());
            assertEquals(1, snap.events().size());
            assertEquals(3L, (long) db.read(r -> HerQueue.lastSeq(r, HER)));

            for (int i = 0; i < EventQueue.DEFAULT_CAP; i++) {
                String body = "<event>fill-" + i + "</event>";
                db.write(tx -> HerQueue.push(tx, HER, queueEvent(EventTypes.SERVER_MESSAGE, body)));
            }

            assertEquals(EventQueue.DEFAULT_CAP, (int) db.read(r -> QueueBook.count(r, HER.toString())));
            HerQueue.Snapshot afterTrim = db.read(r -> HerQueue.readSnapshot(r, HER));
            assertFalse(afterTrim.hadDamagedRows(), "damaged rows must be evicted during trim");
            assertEquals(EventQueue.DEFAULT_CAP, afterTrim.events().size());
            List<SeatEvent> droppedNotes = afterTrim.events().stream()
                    .filter(e -> EventTypes.DROPPED.equals(e.type()))
                    .toList();
            assertEquals(1, droppedNotes.size());
            assertTrue(EventQueue.droppedCount(droppedNotes.get(0).text()) >= 3,
                    "dropped count must include the evicted damaged rows");

            // Next push remains stable at DEFAULT_CAP without lingering damaged rows
            db.write(tx -> HerQueue.push(tx, HER, queueEvent(EventTypes.SERVER_MESSAGE, "<event>steady</event>")));
            assertEquals(EventQueue.DEFAULT_CAP, (int) db.read(r -> QueueBook.count(r, HER.toString())));
            assertFalse(db.read(r -> HerQueue.readSnapshot(r, HER)).hadDamagedRows());
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void prunePicturesSkipsDeletionWhenQueueContainsDamagedRows(Engine engine) throws Exception {
        ExecutorService threads = Executors.newCachedThreadPool();
        StubSeatWorld world = new StubSeatWorld(engine).createdBy(HER, OWNER);
        Seats seats = new Seats(world, threads);
        SeatPipe pipe = SeatPipe.connect(seats, OWNER, Runnable::run, threads);
        SeatClient client = pipe.client();
        try {
            client.open(HER).get(10, TimeUnit.SECONDS);
            client.putPicture(HER, "keep-me", new Picture("image/jpeg", new byte[] {1, 2, 3})).get(10, TimeUnit.SECONDS);
            pipe.disconnect();
            client = SeatPipe.connect(seats, OWNER, Runnable::run, threads).client();
            client.open(HER).get(10, TimeUnit.SECONDS);
            world.database().write(tx -> {
                QueueBook.push(tx, HER.toString(), EventTypes.QUERY, "{corrupt");
                return null;
            }).get(10, TimeUnit.SECONDS);

            client.newConversation(HER, UUID.randomUUID(), List.of());
            client.open(HER).get(10, TimeUnit.SECONDS);

            assertNotNull(client.picture(HER, "keep-me").get(10, TimeUnit.SECONDS));
        } finally {
            seats.clear();
            world.close();
            threads.shutdownNow();
        }
    }

    @Test
    void seatRunThrowingAssertionErrorDoesNotLeakRunningEntrySyncOrAsync() throws Exception {
        // Sync executor path (Seat.run catch Error)
        StubSeatWorld syncBase = new StubSeatWorld(Engine.SQLITE).createdBy(HER, OWNER);
        AtomicBoolean failNext = new AtomicBoolean(true);
        ProgramRunner flakySync = new ProgramRunner() {
            @Override
            public void run(UUID companion, String programId, String code, String description, Modules with,
                            Runnable accepted, Consumer<Program.Outcome> done) {
                if (failNext.getAndSet(false)) {
                    throw new AssertionError("sync boom");
                }
                syncBase.programs.run(companion, programId, code, description, with, accepted, done);
            }

            @Override
            public void cutOff(UUID companion, String programId, boolean stopBody) {
                syncBase.programs.cutOff(companion, programId, stopBody);
            }

            @Override
            public void stopBody(UUID companion) {
                syncBase.programs.stopBody(companion);
            }
        };
        Seats syncSeats = new Seats(new DelegatingWorld(syncBase, Runnable::run, flakySync), Runnable::run);
        try {
            SeatConnection conn = syncSeats.connectionOf(OWNER, msg -> { });
            Seat seat = syncSeats.seatFor(conn, HER);
            seat.attach(conn).get(10, TimeUnit.SECONDS);

            assertThrows(AssertionError.class, () -> seat.run(conn, "same-id", 0L, "return 1;", "desc"));
            assertEquals(Optional.empty(), seat.run(conn, "same-id", 0L, "return 1;", "desc"));
        } finally {
            syncSeats.clear();
            syncBase.close();
        }

        // Async executor path (Seat.start catch Throwable)
        ExecutorService asyncMain = Executors.newSingleThreadExecutor();
        StubSeatWorld asyncBase = new StubSeatWorld(Engine.SQLITE).createdBy(HER, OWNER);
        AtomicBoolean failAsync = new AtomicBoolean(true);
        ProgramRunner flakyAsync = new ProgramRunner() {
            @Override
            public void run(UUID companion, String programId, String code, String description, Modules with,
                            Runnable accepted, Consumer<Program.Outcome> done) {
                if (failAsync.getAndSet(false)) {
                    throw new AssertionError("async boom");
                }
                asyncBase.programs.run(companion, programId, code, description, with, accepted, done);
            }

            @Override
            public void cutOff(UUID companion, String programId, boolean stopBody) {
                asyncBase.programs.cutOff(companion, programId, stopBody);
            }

            @Override
            public void stopBody(UUID companion) {
                asyncBase.programs.stopBody(companion);
            }
        };
        Seats asyncSeats = new Seats(new DelegatingWorld(asyncBase, asyncMain, flakyAsync), Runnable::run);
        try {
            SeatConnection conn = asyncSeats.connectionOf(OWNER, msg -> { });
            Seat seat = asyncSeats.seatFor(conn, HER);
            seat.attach(conn).get(10, TimeUnit.SECONDS);

            ExecutionException failed = assertThrows(ExecutionException.class,
                    () -> seat.run(conn, "async-id", 0L, "return 1;", "desc"));
            assertInstanceOf(AssertionError.class, failed.getCause());
            assertEquals(Optional.empty(), seat.run(conn, "async-id", 0L, "return 1;", "desc"));
        } finally {
            asyncSeats.clear();
            asyncBase.close();
            asyncMain.shutdownNow();
        }
    }

    @Test
    void seatDetachContinuesWhenMainExecutorRejectsCutOff() throws Exception {
        StubSeatWorld base = new StubSeatWorld(Engine.SQLITE).createdBy(HER, OWNER).createdBy(OTHER, OWNER);
        AtomicBoolean reject = new AtomicBoolean(false);
        Executor switchableMain = task -> {
            if (reject.get()) {
                throw new RejectedExecutionException("shutting down");
            }
            task.run();
        };
        AtomicReference<Seats> seatsRef = new AtomicReference<>();
        Seats seats = new Seats(new DelegatingWorld(base, switchableMain, base.programs), Runnable::run);
        seatsRef.set(seats);
        ExecutorService threads = Executors.newCachedThreadPool();
        try {
            SeatPipe pipe = SeatPipe.connect(seats, OWNER, Runnable::run, threads);
            pipe.client().open(HER).get(10, TimeUnit.SECONDS);
            pipe.client().open(OTHER).get(10, TimeUnit.SECONDS);

            SeatConnection conn = seats.connected(OWNER);
            Seat first = seats.seated(HER);
            Seat second = seats.seated(OTHER);
            assertNotNull(first);
            assertNotNull(second);
            assertEquals(Optional.empty(), first.run(conn, "p1", 0L, "1", "d1"));
            assertEquals(Optional.empty(), second.run(conn, "p2", 0L, "2", "d2"));

            reject.set(true);
            assertDoesNotThrow(() -> seats.left(OWNER));
            assertNull(seatsRef.get().seated(HER));
            assertNull(seatsRef.get().seated(OTHER));
        } finally {
            reject.set(false);
            seats.clear();
            base.close();
            threads.shutdownNow();
        }
    }
}
