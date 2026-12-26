package com.dwinovo.numen.api.db;

import com.dwinovo.numen.api.store.StoreException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure JVM tests for transaction rollback on Error and afterCommit listener isolation. */
class DatabaseRollbackTest {

    @TempDir
    Path dir;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<Database> opened = new ArrayList<>();

    @AfterEach
    void closeAll() throws Exception {
        for (Database database : opened) {
            database.close().get(10, TimeUnit.SECONDS);
        }
        executor.shutdown();
    }

    private Database open(Backend backend) throws Exception {
        Schema notes = new Schema("notes", List.of(Step.sql(
                "CREATE TABLE notes (id BIGINT PRIMARY KEY, body VARCHAR(255))")));
        Database database = Database.open(backend, List.of(notes), executor).get(10, TimeUnit.SECONDS);
        opened.add(database);
        return database;
    }

    private static Throwable failure(CompletableFuture<?> future) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
        return e.getCause();
    }

    private static List<Long> ids(Database database) throws Exception {
        return database.read(r -> r.query("SELECT id FROM notes ORDER BY id", row -> row.getLong("id")))
                .get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void assertionErrorRollsBackAndKeepsSubsequentWritesWorking(Engine engine) throws Exception {
        Database database = open(engine.backend(java.nio.file.Files.createDirectories(dir.resolve(engine.name()))));
        database.write(tx -> tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 1L, "committed"))
                .get(10, TimeUnit.SECONDS);

        AssertionError thrown = new AssertionError("boom");
        Throwable failed = failure(database.write(tx -> {
            tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 2L, "rolled_back");
            throw thrown;
        }));

        assertSame(thrown, failed);
        assertEquals(List.of(1L), ids(database));

        database.write(tx -> tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 3L, "after"))
                .get(10, TimeUnit.SECONDS);
        assertEquals(List.of(1L, 3L), ids(database));
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void rollbackFailureIsAddedAsSuppressedOnError(Engine engine) throws Exception {
        Backend real = engine.backend(java.nio.file.Files.createDirectories(dir.resolve(engine.name() + "-rb")));
        AtomicBoolean failRollback = new AtomicBoolean(false);
        Backend failingRollback = new Backend() {
            @Override
            public Connection open() throws SQLException {
                Connection delegate = real.open();
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if ("rollback".equals(method.getName()) && failRollback.get()) {
                                throw new SQLException("rollback boom");
                            }
                            try {
                                return method.invoke(delegate, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }

            @Override
            public void settle(Connection connection) throws SQLException {
                real.settle(connection);
            }
        };

        Database database = open(failingRollback);
        AssertionError thrown = new AssertionError("tx boom");
        failRollback.set(true);
        try {
            Throwable failed = failure(database.write(tx -> {
                tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 1L, "x");
                throw thrown;
            }));
            assertSame(thrown, failed);
            assertEquals(1, failed.getSuppressed().length);
            assertInstanceOf(SQLException.class, failed.getSuppressed()[0]);
            assertEquals("rollback boom", failed.getSuppressed()[0].getMessage());
        } finally {
            failRollback.set(false);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void afterCommitRunsAllListenersWhenFirstThrowsRuntimeException(Engine engine) throws Exception {
        Database database = open(engine.backend(java.nio.file.Files.createDirectories(dir.resolve(engine.name() + "-ac-rt"))));
        List<String> calls = new ArrayList<>();
        IllegalStateException first = new IllegalStateException("first failure");
        IllegalArgumentException second = new IllegalArgumentException("second failure");

        Throwable failed = failure(database.write(tx -> {
            tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 1L, "kept");
            tx.afterCommit(() -> {
                calls.add("one");
                throw first;
            });
            tx.afterCommit(() -> {
                calls.add("two");
                throw second;
            });
            tx.afterCommit(() -> calls.add("three"));
            return null;
        }));

        assertInstanceOf(StoreException.class, failed);
        assertSame(first, failed.getCause());
        assertEquals(1, failed.getSuppressed().length);
        assertSame(second, failed.getSuppressed()[0]);
        assertEquals(List.of("one", "two", "three"), calls);
        assertEquals(List.of(1L), ids(database));
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void afterCommitRunsAllListenersAndRethrowsFirstError(Engine engine) throws Exception {
        Database database = open(engine.backend(java.nio.file.Files.createDirectories(dir.resolve(engine.name() + "-ac-err"))));
        List<String> calls = new ArrayList<>();
        AssertionError first = new AssertionError("first error");
        IllegalStateException second = new IllegalStateException("second runtime");

        Throwable failed = failure(database.write(tx -> {
            tx.update("INSERT INTO notes (id, body) VALUES (?, ?)", 1L, "kept");
            tx.afterCommit(() -> {
                calls.add("one");
                throw first;
            });
            tx.afterCommit(() -> {
                calls.add("two");
                throw second;
            });
            tx.afterCommit(() -> calls.add("three"));
            return null;
        }));

        assertSame(first, failed);
        assertEquals(1, failed.getSuppressed().length);
        assertSame(second, failed.getSuppressed()[0]);
        assertEquals(List.of("one", "two", "three"), calls);
        assertTrue(ids(database).equals(List.of(1L)));
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void readPreservesOriginalExceptionAndAttachesRollbackFailure(Engine engine) throws Exception {
        Backend real = engine.backend(java.nio.file.Files.createDirectories(dir.resolve(engine.name() + "-read-rb")));
        AtomicBoolean failRollback = new AtomicBoolean(false);
        Backend failingRollback = new Backend() {
            @Override
            public Connection open() throws SQLException {
                Connection delegate = real.open();
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if ("rollback".equals(method.getName()) && failRollback.get()) {
                                throw new SQLException("read rollback boom");
                            }
                            try {
                                return method.invoke(delegate, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }

            @Override
            public void settle(Connection connection) throws SQLException {
                real.settle(connection);
            }
        };

        Database database = open(failingRollback);
        failRollback.set(true);
        try {
            IllegalStateException runtime = new IllegalStateException("read runtime boom");
            Throwable failedRuntime = failure(database.read(r -> {
                throw runtime;
            }));
            assertInstanceOf(StoreException.class, failedRuntime);
            assertSame(runtime, failedRuntime.getCause());
            assertEquals(1, runtime.getSuppressed().length);
            assertInstanceOf(SQLException.class, runtime.getSuppressed()[0]);
            assertEquals("read rollback boom", runtime.getSuppressed()[0].getMessage());

            AssertionError error = new AssertionError("read error boom");
            Throwable failedError = failure(database.read(r -> {
                throw error;
            }));
            assertSame(error, failedError);
            assertEquals(1, error.getSuppressed().length);
            assertInstanceOf(SQLException.class, error.getSuppressed()[0]);
            assertEquals("read rollback boom", error.getSuppressed()[0].getMessage());

            Throwable failedCommitRollback = failure(database.read(r -> 42));
            assertInstanceOf(StoreException.class, failedCommitRollback);
            assertInstanceOf(SQLException.class, failedCommitRollback.getCause());
            assertEquals("read rollback boom", failedCommitRollback.getCause().getMessage());
        } finally {
            failRollback.set(false);
        }
    }
}
