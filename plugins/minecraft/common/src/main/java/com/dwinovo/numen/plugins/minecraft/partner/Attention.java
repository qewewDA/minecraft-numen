package com.dwinovo.numen.plugins.minecraft.partner;

import java.util.*;

/** A rolling window of confirmed player actions. No classification on a single block. */
final class Attention {
    enum Activity { IDLE, TRAVEL, MINE, LOG, FARM, BUILD, SEARCH, COMBAT }
    private record Action(Activity kind,long at) {}
    private final ArrayDeque<Action> recent = new ArrayDeque<>();
    private long last = -1;

    void add(Activity kind,long now) {
        if (now < last) recent.clear();
        last=now;
        recent.addLast(new Action(kind,now));
        while (recent.size()>40) recent.removeFirst();
    }

    Activity infer(long now, boolean moving) {
        while (!recent.isEmpty() && (now<recent.getFirst().at || now-recent.getFirst().at>300)) recent.removeFirst();
        Activity fallback=moving ? Activity.TRAVEL : Activity.IDLE;
        if (recent.isEmpty()) return fallback;
        // 最新达到三次的活动优先。切换工作后不必等上一批几十个方块全部过期。
        // 仍然扫完整个危险时间窗，后来的放置不能盖住刚发生的受伤。
        var votes = new int[Activity.values().length];
        var it = recent.descendingIterator();
        Activity selected=null;
        while (it.hasNext()) {
            var e=it.next();
            if (e.kind==Activity.COMBAT) {
                if (now-e.at<=80) return Activity.COMBAT;
            } else if (selected==null && ++votes[e.kind.ordinal()]==3) selected=e.kind;
            if (selected!=null && now-e.at>80) break;
        }
        return selected==null?fallback:selected;
    }

    /** Repeated failure ends the permission for this automatic chore. */
    static long cooldown(int failures) {
        return failures>=3 ? Long.MAX_VALUE : 1200L << Math.max(0,failures);
    }
}
