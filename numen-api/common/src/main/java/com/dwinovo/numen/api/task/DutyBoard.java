package com.dwinovo.numen.api.task;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 一张表只属于一次世界会话。每只同伴一次认领一件事，重新加载后必须先核对现场。 */
final class DutyBoard {
    static final long TERM = 1200L;
    private final Map<UUID, Ticket> held = new HashMap<>();

    record Ticket(UUID owner, UUID worker, String dimension, String work, long expires) {}

    static String key(String text) {
        String value = Normalizer.normalize(text.strip(), Normalizer.Form.NFC);
        if (value.isBlank() || value.length() > 64 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a work name of 1 to 64 characters without control characters.");
        }
        return value;
    }

    synchronized List<Ticket> active(UUID owner, String dimension, long now) {
        held.values().removeIf(t -> t.expires <= now);
        return held.values().stream().filter(t -> t.owner.equals(owner) && t.dimension.equals(dimension))
                .sorted(java.util.Comparator.comparing(Ticket::work)).toList();
    }

    /** 已持有同一件事可续期。切维度后旧任务先到期或由本人显式释放。 */
    synchronized Ticket claim(UUID owner, UUID worker, String dimension, String text, long now) {
        String work = key(text);
        var other = active(owner, dimension, now).stream().filter(t -> t.work.equals(work)).findFirst().orElse(null);
        if (other != null && !worker.equals(other.worker)) return other;
        var mine = held.get(worker);
        if (mine != null && !(mine.owner.equals(owner) && mine.dimension.equals(dimension) && mine.work.equals(work))) {
            throw new IllegalStateException("Release your previous duty or wait until its lease expires.");
        }
        var ticket = new Ticket(owner, worker, dimension, work, Math.addExact(now, TERM));
        held.put(worker, ticket);
        return ticket;
    }

    synchronized boolean release(UUID owner, UUID worker, String dimension, String text, long now) {
        String work = key(text);
        var mine = held.get(worker);
        return mine != null && mine.owner.equals(owner) && mine.dimension.equals(dimension) && mine.work.equals(work)
                && mine.expires > now && held.remove(worker, mine);
    }

    /** 认领只允许每只同伴一件。切维度后仍需等原认领到期，不能把她当作可接替的人。 */
    synchronized boolean occupied(UUID worker, long now) {
        var ticket = held.get(worker);
        return ticket != null && ticket.expires > now;
    }

    synchronized void forget(UUID worker) {
        held.remove(worker);
    }
}
