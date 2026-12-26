package com.dwinovo.numen.api.store;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同一时刻至多一个任务在跑,先交的先跑;一个任务抛出不挡住后面的。 */
class SerialExecutorTest {

    /** 每个任务一条守护线程(程序的执行体在服务端上也是这么起的)。 */
    private static ExecutorService threads() {
        return Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
    }

    @Test
    void tasksFromManyThreadsNeverOverlapAndKeepEachSubmittersOrder() throws InterruptedException {
        SerialExecutor serial = new SerialExecutor(threads());
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        List<String> ran = new ArrayList<>();   // 只在 serial 上改:不需要别的同步
        int threads = 8;
        int each = 200;
        CountDownLatch done = new CountDownLatch(threads * each);
        ExecutorService submitters = threads();
        for (int t = 0; t < threads; t++) {
            int submitter = t;
            submitters.execute(() -> {
                for (int i = 0; i < each; i++) {
                    int n = i;
                    serial.execute(() -> {
                        if (inside.incrementAndGet() > 1) {
                            overlaps.incrementAndGet();
                        }
                        ran.add(submitter + ":" + n);
                        inside.decrementAndGet();
                        done.countDown();
                    });
                }
            });
        }
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(0, overlaps.get());
        for (int t = 0; t < threads; t++) {
            int submitter = t;
            List<Integer> mine = ran.stream().filter(s -> s.startsWith(submitter + ":"))
                    .map(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))).toList();
            assertEquals(each, mine.size());
            assertEquals(mine.stream().sorted().toList(), mine);
        }
    }

    @Test
    void aTaskThatThrowsDoesNotStopTheOnesAfterIt() throws InterruptedException {
        SerialExecutor serial = new SerialExecutor(threads());
        CountDownLatch after = new CountDownLatch(1);
        serial.execute(() -> {
            throw new IllegalStateException("on purpose");
        });
        serial.execute(after::countDown);
        assertTrue(after.await(10, TimeUnit.SECONDS));
    }

    @Test
    void aRejectedSubmissionResetsTheLaneSoLaterTasksStillRun() throws InterruptedException {
        AtomicBoolean rejectNext = new AtomicBoolean(true);
        Executor flakey = command -> {
            if (rejectNext.getAndSet(false)) {
                throw new RejectedExecutionException("rejected");
            }
            command.run();
        };
        SerialExecutor serial = new SerialExecutor(flakey);
        AtomicBoolean firstRan = new AtomicBoolean();
        AtomicBoolean secondRan = new AtomicBoolean();

        assertThrows(RejectedExecutionException.class, () -> serial.execute(() -> firstRan.set(true)));
        assertFalse(firstRan.get());
        assertTrue(serial.idle());
        assertTrue(serial.awaitIdle(1, TimeUnit.SECONDS));

        serial.execute(() -> secondRan.set(true));
        assertTrue(secondRan.get());
        assertTrue(serial.idle());
    }

    @Test
    void aRejectedSubmissionPreservesConcurrentQueuedTaskUntilNextExecute() {
        AtomicBoolean rejectNext = new AtomicBoolean(true);
        SerialExecutor[] holder = new SerialExecutor[1];
        List<String> ran = new ArrayList<>();
        Executor flakey = command -> {
            if (rejectNext.getAndSet(false)) {
                holder[0].execute(() -> ran.add("queued"));
                throw new RejectedExecutionException("rejected");
            }
            command.run();
        };
        SerialExecutor serial = new SerialExecutor(flakey);
        holder[0] = serial;

        assertThrows(RejectedExecutionException.class, () -> serial.execute(() -> ran.add("rejected")));
        assertFalse(serial.idle());
        assertEquals(List.of(), ran);

        serial.execute(() -> ran.add("next"));
        assertEquals(List.of("queued", "next"), ran);
        assertTrue(serial.idle());
    }

    @Test
    void aRejectedDuplicateRunnableRemovesTheLastSubmissionAndPreservesOrder() {
        AtomicInteger rejections = new AtomicInteger();
        List<String> order = new ArrayList<>();
        Runnable same = () -> order.add("same");
        SerialExecutor[] ref = new SerialExecutor[1];
        Executor switching = command -> {
            int n = rejections.incrementAndGet();
            if (n == 1) {
                ref[0].execute(same);
                ref[0].execute(() -> order.add("other"));
                throw new RejectedExecutionException("first");
            }
            if (n == 2) {
                throw new RejectedExecutionException("second");
            }
            command.run();
        };
        SerialExecutor exec = new SerialExecutor(switching);
        ref[0] = exec;

        // Leave [same, other] queued, then reject a second submission of the exact same Runnable instance.
        assertThrows(RejectedExecutionException.class, () -> exec.execute(same));
        assertThrows(RejectedExecutionException.class, () -> exec.execute(same));
        exec.execute(() -> order.add("next"));
        assertEquals(List.of("same", "other", "next"), order);
        assertTrue(exec.idle());
    }

    @Test
    void awaitIdleWaitsUntilQueuedTasksAfterRejectionAreDrained() throws InterruptedException {
        AtomicBoolean rejectNext = new AtomicBoolean(true);
        SerialExecutor[] holder = new SerialExecutor[1];
        List<String> ran = new ArrayList<>();
        Executor flakey = command -> {
            if (rejectNext.getAndSet(false)) {
                holder[0].execute(() -> ran.add("queued"));
                throw new RejectedExecutionException("rejected");
            }
            command.run();
        };
        SerialExecutor serial = new SerialExecutor(flakey);
        holder[0] = serial;

        assertThrows(RejectedExecutionException.class, () -> serial.execute(() -> ran.add("rejected")));
        assertFalse(serial.idle());
        assertFalse(serial.awaitIdle(30, TimeUnit.MILLISECONDS));

        serial.execute(() -> ran.add("next"));
        assertTrue(serial.awaitIdle(1, TimeUnit.SECONDS));
        assertEquals(List.of("queued", "next"), ran);
    }
}
