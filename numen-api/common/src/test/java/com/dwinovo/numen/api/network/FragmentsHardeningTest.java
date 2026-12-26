package com.dwinovo.numen.api.network;

import com.dwinovo.numen.api.network.payload.FragmentPayload;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Security hardening tests for {@link Fragments} and {@link NumenNetwork}:
 * idle partial eviction, cross-connection global byte cap, and pre-decode route checks.
 */
@Tag("mc")
class FragmentsHardeningTest {

    private static final ResourceLocation KIND = new ResourceLocation("numen", "hardening_test_frag");
    private static final ResourceLocation NON_FRAG_KIND = new ResourceLocation("numen", "hardening_non_frag");

    private static FragmentPayload fragment(Wire wire, int id, int index, int count, ResourceLocation kind, byte[] chunk) {
        return new FragmentPayload(FragmentPayload.idOf(wire), id, index, count,
                index == 0 ? Optional.of(kind) : Optional.empty(), chunk);
    }

    @Test
    void expiredPartialAssembliesAreEvictedAndReleaseGlobalBytes() {
        long baseline = Fragments.globalAssemblingBytes();
        AtomicLong clock = new AtomicLong(1_000_000L);
        Wire wire = Wire.TO_CLIENT;
        int chunk = Fragments.chunkBytes(wire);
        Fragments.Inbox inbox = new Fragments.Inbox(wire, clock::get);
        try {
            assertInstanceOf(Fragments.Pending.class,
                    inbox.accept(fragment(wire, 1, 0, 2, KIND, new byte[chunk])));
            assertEquals(1, inbox.assembling());
            assertEquals(baseline + chunk, Fragments.globalAssemblingBytes());

            clock.addAndGet(Fragments.ASSEMBLY_TIMEOUT_NANOS);
            assertEquals(0, inbox.assembling());
            assertEquals(baseline, Fragments.globalAssemblingBytes());
        } finally {
            inbox.clear();
        }
    }

    @Test
    void globalByteCapRejectsFragmentsAcrossConnectionsAndReclaimsOnClear() {
        long baseline = Fragments.globalAssemblingBytes();
        Wire wire = Wire.TO_CLIENT;
        int chunk = Fragments.chunkBytes(wire);
        int chunksPerMessage = (int) (Wire.MESSAGE_BYTES / chunk);
        int maxMessages = (int) (Fragments.GLOBAL_ASSEMBLING_BYTES_LIMIT / ((long) chunksPerMessage * chunk));

        byte[] fullChunk = new byte[chunk];
        List<Fragments.Inbox> inboxes = new ArrayList<>();
        try {
            boolean hitCap = false;
            int msgId = 0;
            outer:
            for (int boxIdx = 0; boxIdx < maxMessages + 2; boxIdx++) {
                Fragments.Inbox inbox = new Fragments.Inbox(wire);
                inboxes.add(inbox);
                for (int slot = 0; slot < Wire.ASSEMBLING; slot++) {
                    msgId++;
                    for (int idx = 0; idx < chunksPerMessage; idx++) {
                        Fragments.Outcome outcome = inbox.accept(
                                fragment(wire, msgId, idx, chunksPerMessage + 1, KIND, fullChunk));
                        if (outcome instanceof Fragments.Rejected rejected) {
                            assertTrue(rejected.why().contains("global"), rejected.why());
                            hitCap = true;
                            break outer;
                        }
                    }
                }
            }
            assertTrue(hitCap, "expected cross-connection global byte cap to reject excess fragments");
        } finally {
            inboxes.forEach(Fragments.Inbox::clear);
        }
        assertEquals(baseline, Fragments.globalAssemblingBytes());
    }

    @Test
    void expiredPartialAssembliesInOtherInboxesAreEvictedWhenGlobalCapIsHit() {
        long baseline = Fragments.globalAssemblingBytes();
        AtomicLong staleClock = new AtomicLong(1_000_000L);
        AtomicLong healthyClock = new AtomicLong(1_000_000L);
        Wire wire = Wire.TO_CLIENT;
        int chunk = Fragments.chunkBytes(wire);
        int chunksPerMessage = (int) (Wire.MESSAGE_BYTES / chunk);
        int maxMessages = (int) (Fragments.GLOBAL_ASSEMBLING_BYTES_LIMIT / ((long) chunksPerMessage * chunk));

        byte[] fullChunk = new byte[chunk];
        List<Fragments.Inbox> staleInboxes = new ArrayList<>();
        Fragments.Inbox healthy = new Fragments.Inbox(wire, healthyClock::get);
        try {
            int msgId = 0;
            outer:
            for (int boxIdx = 0; boxIdx < maxMessages + 2; boxIdx++) {
                Fragments.Inbox stale = new Fragments.Inbox(wire, staleClock::get);
                staleInboxes.add(stale);
                for (int slot = 0; slot < Wire.ASSEMBLING; slot++) {
                    msgId++;
                    for (int idx = 0; idx < chunksPerMessage; idx++) {
                        if (Fragments.globalAssemblingBytes() + chunk > Fragments.GLOBAL_ASSEMBLING_BYTES_LIMIT) {
                            break outer;
                        }
                        assertInstanceOf(Fragments.Pending.class,
                                stale.accept(fragment(wire, msgId, idx, chunksPerMessage + 1, KIND, fullChunk)));
                    }
                }
            }
            // 未超时前,健康连接仍会被全局上限拒绝。
            Fragments.Outcome rejectedBeforeTimeout =
                    healthy.accept(fragment(wire, 999_001, 0, 2, KIND, fullChunk));
            assertInstanceOf(Fragments.Rejected.class, rejectedBeforeTimeout);
            assertTrue(((Fragments.Rejected) rejectedBeforeTimeout).why().contains("global"));

            // 仅推进闲置连接的时钟,不主动访问它们;健康连接发片时应跨连接回收超时残片并成功。
            staleClock.addAndGet(Fragments.ASSEMBLY_TIMEOUT_NANOS);
            assertInstanceOf(Fragments.Pending.class,
                    healthy.accept(fragment(wire, 999_002, 0, 2, KIND, fullChunk)));
            assertEquals(baseline + chunk, Fragments.globalAssemblingBytes());
        } finally {
            healthy.clear();
            staleInboxes.forEach(Fragments.Inbox::clear);
        }
        assertEquals(baseline, Fragments.globalAssemblingBytes());
    }

    @Test
    void nonFragmentableRouteIsRejectedBeforeDecoding() {
        AtomicBoolean decoderCalled = new AtomicBoolean();
        NumenNetwork.registerRouteForTest(Wire.TO_SERVER, NON_FRAG_KIND, buf -> {
            decoderCalled.set(true);
            throw new AssertionError("decoder must not be called for non-fragmentable route");
        }, false);
        Fragments.Inbox inbox = new Fragments.Inbox(Wire.TO_SERVER);
        try {
            FragmentPayload single = fragment(Wire.TO_SERVER, 77, 0, 1, NON_FRAG_KIND, new byte[]{1, 2, 3});
            assertNull(NumenNetwork.assembled(inbox, single));
            assertFalse(decoderCalled.get(), "non-fragmentable route must be rejected before decode");
            assertEquals(0, inbox.assembling(), "non-fragmentable fragment 0 must not start an assembly");
        } finally {
            inbox.clear();
            NumenNetwork.clearRouteForTest(Wire.TO_SERVER, NON_FRAG_KIND);
        }
    }

    @Test
    void deadInboxRefReclaimsStrandedBytesWithoutDoubleReleaseOrUnderflow() {
        long baseline = Fragments.globalAssemblingBytes();
        Wire wire = Wire.TO_CLIENT;
        int chunk = Fragments.chunkBytes(wire);
        byte[] fullChunk = new byte[chunk];

        Fragments.Inbox abandoned = new Fragments.Inbox(wire);
        Fragments.Inbox fresh = new Fragments.Inbox(wire);
        try {
            assertInstanceOf(Fragments.Pending.class,
                    abandoned.accept(fragment(wire, 101, 0, 2, KIND, fullChunk)));
            assertEquals(baseline + chunk, Fragments.globalAssemblingBytes());

            // Simulate GC enqueuing the weak ref without calling clear().
            abandoned.enqueueRefForTest();
            Fragments.purgeDeadRefs();
            assertEquals(baseline, Fragments.globalAssemblingBytes());

            // Subsequent clear() and repeated purge must not subtract twice or go negative.
            abandoned.clear();
            Fragments.purgeDeadRefs();
            assertEquals(baseline, Fragments.globalAssemblingBytes());
            assertTrue(Fragments.globalAssemblingBytes() >= 0L);

            // Also verify automatic reclamation when another inbox registers.
            Fragments.Inbox abandoned2 = new Fragments.Inbox(wire);
            assertInstanceOf(Fragments.Pending.class,
                    abandoned2.accept(fragment(wire, 102, 0, 2, KIND, fullChunk)));
            assertEquals(baseline + chunk, Fragments.globalAssemblingBytes());
            abandoned2.enqueueRefForTest();

            assertInstanceOf(Fragments.Pending.class,
                    fresh.accept(fragment(wire, 103, 0, 2, KIND, fullChunk)));
            assertEquals(baseline + chunk, Fragments.globalAssemblingBytes());
            abandoned2.clear();
        } finally {
            fresh.clear();
            abandoned.clear();
        }
        assertEquals(baseline, Fragments.globalAssemblingBytes());
    }
}
