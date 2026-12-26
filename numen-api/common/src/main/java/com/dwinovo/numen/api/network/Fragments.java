package com.dwinovo.numen.api.network;

import com.dwinovo.numen.api.network.payload.FragmentPayload;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 超过单包上限的消息怎么切、怎么拼({@link Wire} 说了为什么在自己的载荷层做、各个数从哪来)。
 *
 * <h2>切</h2>
 * {@link #packets} 是一个包在一个方向上真正送出去的样子:没实现 {@link Wire.Fragmentable} 的包是 {@link Wire#fit} 量过的
 * 那一个;可分片的包编码一遍,装得下单包上限就是它自己(没有任何额外字节),装不下切成 {@link #chunkBytes} 一段的
 * {@link FragmentPayload},除最后一片外片片等长,连续发出,不逐片等确认。
 *
 * <h2>拼</h2>
 * 每个连接有一个 {@link Inbox},按消息 id 记着拼装中的消息。收到的片不合规矩就当场拒收并丢弃那一整条消息(接下来属于它的片
 * 没有去处,悄悄放过):片的编号不连续、片不是满的(最后一片除外)、声明的片数多过装满 {@link Wire#MESSAGE_BYTES} 要的、已收的字节超过它、
 * 同时拼装的消息多过 {@link Wire#ASSEMBLING}。<b>每片必须是满的</b>是为了防放大:发送方用一字节的片填满总数,
 * 每片的对象头就比内容大几十倍。
 */
public final class Fragments {

    /** 一片里留给包头的字节:三个 VarInt(至多 15 字节)、第 0 片的原包种类(至多 64 个字符的 id 加长度前缀)、字节数组的长度前缀。取 128,有余。 */
    static final int HEADER_BYTES = 128;
    /** 残片最长闲置时间:30 秒,超时惰性清理并回收全局字节计数。 */
    static final long ASSEMBLY_TIMEOUT_NANOS = 30_000_000_000L;
    /** 跨所有连接的拼装中字节全局上限:128 MiB。 */
    static final long GLOBAL_ASSEMBLING_BYTES_LIMIT = 128L << 20;

    private static final AtomicInteger NEXT_ID = new AtomicInteger();
    private static final AtomicLong GLOBAL_ASSEMBLING_BYTES = new AtomicLong();
    /** 仅弱引用保存有残片的 Inbox,并随引用记录其预留字节,GC 回收后可归还全局计数。 */
    private static final class InboxRef extends WeakReference<Inbox> {
        private final AtomicLong reservedBytes = new AtomicLong();

        InboxRef(Inbox referent, ReferenceQueue<Inbox> queue) {
            super(referent, queue);
        }

        void addBytes(long amount) {
            if (amount > 0) {
                reservedBytes.addAndGet(amount);
            }
        }

        void releaseBytes(long amount) {
            if (amount <= 0) {
                return;
            }
            while (true) {
                long current = reservedBytes.get();
                long released = Math.min(current, amount);
                if (released <= 0) {
                    return;
                }
                if (reservedBytes.compareAndSet(current, current - released)) {
                    subtractGlobalBytes(released);
                    return;
                }
            }
        }

        void releaseAllBytes() {
            long drained = reservedBytes.getAndSet(0L);
            if (drained > 0) {
                subtractGlobalBytes(drained);
            }
        }
    }

    /** 仅弱引用保存有残片的 Inbox,避免泄漏已断开的连接;触及全局字节上限时跨连接清理超时残片。 */
    private static final ReferenceQueue<Inbox> DEAD_INBOXES = new ReferenceQueue<>();
    private static final Set<InboxRef> ACTIVE_INBOXES = ConcurrentHashMap.newKeySet();

    private Fragments() {}

    /** 这个方向上一片里装多少字节的原包内容。 */
    public static int chunkBytes(Wire direction) {
        return direction.bytes() - HEADER_BYTES;
    }

    /** 一条合规的消息在这个方向上至多切成几片。 */
    static int maxCount(Wire direction) {
        return (Wire.MESSAGE_BYTES + chunkBytes(direction) - 1) / chunkBytes(direction);
    }

    /**
     * 这个包在这个方向上真正送出去的包,按先后。
     *
     * @throws IllegalStateException 可分片的包连整条消息的上限都装不下(发送方应当先用 {@link Wire#carries} 量,装不下不送);
     *                               别的包的情形见 {@link Wire#fit}
     */
    public static <T extends NumenPayload> List<NumenPayload> packets(Wire direction, T payload) {
        if (!(payload instanceof Wire.Fragmentable)) {
            return List.of(direction.fit(payload));
        }
        byte[] encoded = encode(payload);
        if (direction.holds(encoded.length)) {
            return List.of(payload);
        }
        return split(direction, NEXT_ID.getAndIncrement(), payload.id(), encoded);
    }

    /** 把编码后的字节切成片。 */
    static List<NumenPayload> split(Wire direction, int id, ResourceLocation kind, byte[] encoded) {
        if (!direction.carries(encoded.length)) {
            throw new IllegalStateException(kind + " came to " + encoded.length + " bytes, over the "
                    + Wire.MESSAGE_BYTES + " bytes one message " + direction + " carries; whoever sends it checks "
                    + "Wire.carries first");
        }
        int chunk = chunkBytes(direction);
        int count = (encoded.length + chunk - 1) / chunk;
        List<NumenPayload> out = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            byte[] piece = Arrays.copyOfRange(encoded, index * chunk, Math.min(encoded.length, (index + 1) * chunk));
            out.add(new FragmentPayload(FragmentPayload.idOf(direction), id, index, count,
                    index == 0 ? Optional.of(kind) : Optional.empty(), piece));
        }
        return out;
    }

    /**
     * 一个包经过这个方向的线之后对端拿到的样子:切、每个包编一遍再解一遍、对端的收件箱拼回、解码——收发两头用的部件
     * 都是产品里的,只是不出进程。没有真网线的地方(GameTest、评测、回环的客户端)用它。
     */
    public static <T extends NumenPayload> T crossed(Wire direction, Function<FriendlyByteBuf, T> decoder, T payload) {
        Inbox inbox = new Inbox(direction);
        for (NumenPayload packet : packets(direction, payload)) {
            if (!(packet instanceof FragmentPayload fragment)) {
                @SuppressWarnings("unchecked") // 不是片的就是 payload 自己,或它缩成的样子
                T single = (T) packet;
                return decode(decoder, encode(single));
            }
            FragmentPayload arrived = decode(FragmentPayload.decoderOf(direction), encode(fragment));
            Outcome outcome = inbox.accept(arrived);
            if (outcome instanceof Complete whole) {
                return decode(decoder, whole.bytes());
            }
            if (outcome instanceof Rejected rejected) {
                throw new IllegalStateException(rejected.why());
            }
        }
        throw new IllegalStateException(payload.id() + " was cut into fragments that never completed");
    }

    private static byte[] encode(NumenPayload payload) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            payload.write(buf);
            return ByteBufUtil.getBytes(buf);
        } finally {
            buf.release();
        }
    }

    /**
     * 拼回的字节解成原包。
     *
     * @throws DecoderException 字节读不成这种包,或读完还剩字节
     */
    public static <T> T decode(Function<FriendlyByteBuf, T> decoder, byte[] bytes) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        try {
            T payload = decoder.apply(buf);
            if (buf.isReadable()) {
                throw new DecoderException("a fragmented message had " + buf.readableBytes() + " bytes left over");
            }
            return payload;
        } finally {
            buf.release();
        }
    }

    /** 收一片之后消息的去向。 */
    public sealed interface Outcome permits Pending, Complete, Rejected {}

    /** 还没收齐,或这一片属于一条已经丢弃的消息:没有什么要做。 */
    public record Pending() implements Outcome {}

    /** 收齐了:原包的种类与编码后的字节。 */
    public record Complete(ResourceLocation kind, byte[] bytes) implements Outcome {}

    /** 这一片不合规矩,它所在的整条消息已经丢弃。 */
    public record Rejected(String why) implements Outcome {}

    private static boolean reserveGlobalBytes(int amount, Inbox requester) {
        if (tryReserveGlobalBytes(amount)) {
            return true;
        }
        sweepExpiredInboxes(requester);
        return tryReserveGlobalBytes(amount);
    }

    private static boolean tryReserveGlobalBytes(int amount) {
        while (true) {
            long current = GLOBAL_ASSEMBLING_BYTES.get();
            if (current + amount > GLOBAL_ASSEMBLING_BYTES_LIMIT) {
                return false;
            }
            if (GLOBAL_ASSEMBLING_BYTES.compareAndSet(current, current + amount)) {
                return true;
            }
        }
    }

    private static void subtractGlobalBytes(long amount) {
        if (amount <= 0) {
            return;
        }
        while (true) {
            long current = GLOBAL_ASSEMBLING_BYTES.get();
            long next = Math.max(0L, current - amount);
            if (GLOBAL_ASSEMBLING_BYTES.compareAndSet(current, next)) {
                return;
            }
        }
    }

    static void purgeDeadRefs() {
        Reference<? extends Inbox> dead;
        while ((dead = DEAD_INBOXES.poll()) != null) {
            if (ACTIVE_INBOXES.remove(dead) && dead instanceof InboxRef ref) {
                ref.releaseAllBytes();
            }
        }
    }

    private static void sweepExpiredInboxes(Inbox requester) {
        purgeDeadRefs();
        for (InboxRef ref : ACTIVE_INBOXES) {
            Inbox inbox = ref.get();
            if (inbox == null) {
                if (ACTIVE_INBOXES.remove(ref)) {
                    ref.releaseAllBytes();
                }
            } else if (inbox != requester) {
                // 使用 tryLock 非阻塞跳过正在活跃处理的 Inbox,避免双边互等造成死锁。
                inbox.tryEvictExpired();
            }
        }
    }

    static long globalAssemblingBytes() {
        return GLOBAL_ASSEMBLING_BYTES.get();
    }

    /** 一个连接在一个方向上收到的、拼装中的消息。线程:任何线程。 */
    public static final class Inbox {

        private static final class Assembly {
            final ResourceLocation kind;
            final int count;
            final List<byte[]> chunks = new ArrayList<>();
            int bytes;
            long lastActiveNanos;

            Assembly(ResourceLocation kind, int count, long nowNanos) {
                this.kind = kind;
                this.count = count;
                this.lastActiveNanos = nowNanos;
            }
        }

        private final Wire direction;
        private final LongSupplier clock;
        private final ReentrantLock lock = new ReentrantLock();
        private final Map<Integer, Assembly> assembling = new HashMap<>();
        private InboxRef registryRef;

        public Inbox(Wire direction) {
            this(direction, System::nanoTime);
        }

        Inbox(Wire direction, LongSupplier clock) {
            this.direction = direction;
            this.clock = clock;
        }

        public Wire direction() {
            return direction;
        }

        /** 现在拼装中的消息数(会先惰性清理过期残片)。 */
        public int assembling() {
            lock.lock();
            try {
                evictExpired(clock.getAsLong());
                return assembling.size();
            } finally {
                lock.unlock();
            }
        }

        /** 连接断了:没收完的残片全丢,并归还全局字节计数。 */
        public void clear() {
            lock.lock();
            try {
                for (Assembly assembly : assembling.values()) {
                    releaseBytes(assembly.bytes);
                }
                assembling.clear();
                unregister();
            } finally {
                lock.unlock();
            }
        }

        private void ensureRegistered() {
            if (registryRef == null) {
                purgeDeadRefs();
                registryRef = new InboxRef(this, DEAD_INBOXES);
                ACTIVE_INBOXES.add(registryRef);
            }
        }

        private void unregister() {
            if (registryRef != null) {
                InboxRef ref = registryRef;
                registryRef = null;
                ACTIVE_INBOXES.remove(ref);
                ref.clear();
                ref.releaseAllBytes();
            }
        }

        private void releaseBytes(int bytes) {
            if (bytes > 0 && registryRef != null) {
                registryRef.releaseBytes(bytes);
            }
        }

        /** Test hook: enqueue this inbox's weak ref as GC would so dead-ref reclamation is deterministic. */
        void enqueueRefForTest() {
            lock.lock();
            try {
                if (registryRef != null) {
                    registryRef.enqueue();
                }
            } finally {
                lock.unlock();
            }
        }

        private void removeAssembly(int id) {
            Assembly removed = assembling.remove(id);
            if (removed != null) {
                releaseBytes(removed.bytes);
            }
            if (assembling.isEmpty()) {
                unregister();
            }
        }

        private void tryEvictExpired() {
            if (!lock.tryLock()) {
                return;
            }
            try {
                evictExpired(clock.getAsLong());
            } finally {
                lock.unlock();
            }
        }

        private void evictExpired(long nowNanos) {
            if (assembling.isEmpty()) {
                unregister();
                return;
            }
            assembling.entrySet().removeIf(entry -> {
                Assembly assembly = entry.getValue();
                if (nowNanos - assembly.lastActiveNanos >= ASSEMBLY_TIMEOUT_NANOS) {
                    releaseBytes(assembly.bytes);
                    return true;
                }
                return false;
            });
            if (assembling.isEmpty()) {
                unregister();
            }
        }

        public Outcome accept(FragmentPayload fragment) {
            lock.lock();
            try {
                long now = clock.getAsLong();
                evictExpired(now);
                int chunk = chunkBytes(direction);
                int id = fragment.message();
                int size = fragment.chunk().length;
                if (fragment.count() < 1 || fragment.count() > maxCount(direction) || fragment.index() < 0
                        || fragment.index() >= fragment.count() || size < 1 || size > chunk) {
                    removeAssembly(id);
                    return new Rejected("message " + id + " has a fragment " + fragment.index() + " of "
                            + fragment.count() + " that is not one");
                }
                boolean last = fragment.index() == fragment.count() - 1;
                if (!last && size != chunk) {
                    removeAssembly(id);
                    return new Rejected("message " + id + " has fragment " + fragment.index() + " of " + size
                            + " bytes that is not full (" + chunk + ")");
                }
                Assembly message;
                if (fragment.index() == 0) {
                    if (assembling.containsKey(id)) {
                        removeAssembly(id);
                        return new Rejected("message " + id + " started again before it was complete");
                    }
                    if (assembling.size() >= Wire.ASSEMBLING) {
                        return new Rejected("message " + id + " would be the " + (assembling.size() + 1)
                                + "th being assembled on this connection, over " + Wire.ASSEMBLING);
                    }
                    if (fragment.inner().isEmpty()) {
                        return new Rejected("message " + id + " has no payload kind in fragment 0");
                    }
                    message = new Assembly(fragment.inner().get(), fragment.count(), now);
                    assembling.put(id, message);
                    ensureRegistered();
                } else {
                    message = assembling.get(id);
                    if (message == null) {
                        return new Pending();   // 一条已经丢弃的消息的后半
                    }
                    if (fragment.index() != message.chunks.size() || fragment.count() != message.count) {
                        removeAssembly(id);
                        return new Rejected("message " + id + " got fragment " + fragment.index() + " of "
                                + fragment.count() + " after " + message.chunks.size() + " of " + message.count);
                    }
                }
                if ((long) message.bytes + size > Wire.MESSAGE_BYTES) {
                    removeAssembly(id);
                    return new Rejected("message " + id + " is over " + Wire.MESSAGE_BYTES + " bytes");
                }
                if (!reserveGlobalBytes(size, this)) {
                    removeAssembly(id);
                    return new Rejected("global fragmented message buffer limit (" + GLOBAL_ASSEMBLING_BYTES_LIMIT
                            + " bytes) reached");
                }
                if (registryRef != null) {
                    registryRef.addBytes(size);
                }
                message.chunks.add(fragment.chunk());
                message.bytes += size;
                message.lastActiveNanos = now;
                if (message.chunks.size() < message.count) {
                    return new Pending();
                }
                assembling.remove(id);
                releaseBytes(message.bytes);
                if (assembling.isEmpty()) {
                    unregister();
                }
                byte[] whole = new byte[message.bytes];
                int at = 0;
                for (byte[] piece : message.chunks) {
                    System.arraycopy(piece, 0, whole, at, piece.length);
                    at += piece.length;
                }
                return new Complete(message.kind, whole);
            } finally {
                lock.unlock();
            }
        }
    }
}
