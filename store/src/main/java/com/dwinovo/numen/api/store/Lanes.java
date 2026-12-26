package com.dwinovo.numen.api.store;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 磁盘写的车道:一个键(一只同伴、一位玩家)一条串行车道,车道之间并行。同一个键下的所有写——对话日志、收件箱、札记、
 * 目标——按提交顺序落盘,不同的键互不等。只有这一条写路径:没有"这一条要紧所以同步写"的特例,停机时把各条车道排空
 * ({@link #drain}),崩溃最多丢车道里还没写下去的那几毫秒。
 *
 * <p>线程:任何线程。
 */
public final class Lanes {

    private static final class Entry {
        final SerialExecutor lane;
        final Executor handle;

        Entry(SerialExecutor lane, Executor handle) {
            this.lane = lane;
            this.handle = handle;
        }
    }

    private final Executor delegate;
    private final Consumer<StoreException> onError;
    private final Map<String, Entry> lanes = new ConcurrentHashMap<>();

    /**
     * @param delegate 真正跑磁盘任务的执行器(各车道共用)
     * @param onError  写失败的去处,可能在执行器的线程上被调用
     */
    public Lanes(Executor delegate, Consumer<StoreException> onError) {
        this.delegate = delegate;
        this.onError = onError;
    }

    /** 这个键的车道,接成 {@link Io};同一键在 {@link #forget} 前复用同一句柄,提交时按需建或复用车道。 */
    public Io io(String key) {
        Entry entry = lanes.computeIfAbsent(key,
                k -> new Entry(new SerialExecutor(delegate), task -> submit(k, task)));
        return new Io(entry.handle, onError);
    }

    private void submit(String key, Runnable task) {
        SerialExecutor[] toStart = new SerialExecutor[1];
        // 在 map 锁内只做入队,不调 delegate.execute,避免同步执行器回调本类时死锁
        lanes.compute(key, (k, existing) -> {
            Entry entry = existing != null ? existing
                    : new Entry(new SerialExecutor(delegate), t -> submit(k, t));
            if (entry.lane.enqueue(task)) {
                toStart[0] = entry.lane;
            }
            return entry;
        });
        if (toStart[0] != null) {
            toStart[0].startDrain(task);
        }
    }

    /**
     * 等各条车道里已交的写都落下去,至多 {@code timeout}(整体,不是每条)。
     *
     * @return 全排空了为 true;超时为 false(日志里该记一笔:有写没落下去)
     */
    public boolean drain(long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        boolean all = true;
        for (Entry entry : lanes.values()) {
            long left = Math.max(0, deadline - System.nanoTime());
            all &= entry.lane.awaitIdle(left, TimeUnit.NANOSECONDS);
        }
        return all;
    }

    /** 此刻还有写没落下去的车道:有就是一句说明,没有是 {@code null}。只读;GameTest 服务器每刻据此等写盘落定。 */
    public String busy() {
        long writing = lanes.values().stream().filter(entry -> !entry.lane.idle()).count();
        return writing == 0 ? null : writing + " disk lane(s) still writing";
    }

    /**
     * 这个键不会再有写了(同伴被遣散):车道里已交的活(删她的家)都落下去之后不再留。落下去之前它照样算在 {@link #busy} 与
     * {@link #drain} 里:当场拿走的话,停机排空与 GameTest 每刻的等待都看不见这条车道上还在跑的活。
     */
    public void forget(String key) {
        SerialExecutor[] target = new SerialExecutor[1];
        boolean[] start = new boolean[1];
        Runnable[] cleanupRef = new Runnable[1];
        lanes.computeIfPresent(key, (k, entry) -> {
            if (entry.lane.idle()) {
                return null;
            }
            target[0] = entry.lane;
            cleanupRef[0] = () -> lanes.computeIfPresent(key,
                    (k2, current) -> current == entry && !entry.lane.hasQueued() ? null : current);
            start[0] = entry.lane.enqueue(cleanupRef[0]);
            return entry;
        });
        if (start[0]) {
            target[0].startDrain(cleanupRef[0]);
        }
    }
}
