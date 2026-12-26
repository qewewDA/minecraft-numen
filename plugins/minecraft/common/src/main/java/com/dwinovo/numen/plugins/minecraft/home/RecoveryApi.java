package com.dwinovo.numen.plugins.minecraft.home;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.api.sdk.Doc;
import com.dwinovo.numen.api.sdk.Example;
import com.dwinovo.numen.api.sdk.Fn;
import com.dwinovo.numen.api.sdk.Pending;
import com.dwinovo.numen.api.sdk.ServerCall;
import com.dwinovo.numen.plugins.minecraft.place.PlaceBook;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Deed;
import com.dwinovo.numen.plugins.minecraft.task.station.StationTaskRecord.Move;
import com.dwinovo.numen.plugins.minecraft.tools.station.Stations;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.failure;
import static com.dwinovo.numen.plugins.minecraft.home.ProjectBook.invalid;

/** 预约与交还仅属于本次实体会话。数量按完整物品种类算净增，不推断掉落物属于谁。 */
public final class RecoveryApi {
    private RecoveryApi() {}
    private static final Map<NumenPlayer,Trip> TRIPS = new WeakHashMap<>();

    private static final class Trip {
        final UUID owner;
        final HomesteadApi.DeathSite site;
        final List<Stacks.Kind> before;
        final List<Receipt> receipts = new ArrayList<>();
        boolean sealed;
        Trip(NumenPlayer her, HomesteadApi.DeathSite site) {
            this.owner = her.getOwnerUuid();
            this.site = site;
            before = Stacks.kinds(her.getInventory().items);
        }
    }

    private static final class Receipt {
        final String entry = UUID.randomUUID().toString();
        final Stacks.Kind gain;
        boolean attempted;
        boolean returned;
        Receipt(Stacks.Kind gain) { this.gain = gain; }
    }

    public record Gain(String entry, String item, String kind, int count, boolean attempted, boolean returned) {}
    public record Report(HomesteadApi.DeathSite site, boolean sealed, List<Gain> items) {}
    public record Return(@Doc("Exact entry from a sealed recovery report.") String entry,
                         @Doc("Owner-selected single chest or barrel.") BlockPos chest,
                         @Doc("Only true with the owner's explicit approval.") boolean confirmed) {}

    private static int count(List<Stacks.Kind> kinds, ItemStack sample) {
        return kinds.stream().filter(k -> Stacks.sameKind(k.sample(), sample)).mapToInt(Stacks.Kind::count).sum();
    }

    static List<Stacks.Kind> gains(List<Stacks.Kind> before, Iterable<ItemStack> carried) {
        var result = new ArrayList<Stacks.Kind>();
        for (var kind : Stacks.kinds(carried)) {
            int n = kind.count() - count(before, kind.sample());
            if (n > 0) result.add(new Stacks.Kind(kind.sample(), n));
        }
        return List.copyOf(result);
    }

    private static HomesteadApi.DeathSite site(ServerCall call) {
        var her = call.her();
        var owner = her.resolveOwnerPlayer();
        if (owner == null || !owner.getUUID().equals(her.getOwnerUuid())) throw failure("Owner unavailable.");
        return HomesteadApi.ownerDeathSite(call).filter(HomesteadApi.DeathSite::here)
                .orElseThrow(() -> failure("No death site in this dimension."));
    }

    private static Trip trip(ServerCall call) {
        var her = call.her();
        var trip = TRIPS.get(her);
        if (trip == null || !trip.owner.equals(her.getOwnerUuid()) || !trip.site.equals(site(call))) {
            throw failure("Recovery session, owner or death location changed. Check items manually.");
        }
        return trip;
    }

    @Fn("Snapshot this backpack before a requested recovery trip. Replaces previous receipts for this body.")
    @Example("minecraft.begin_recovery()")
    public static HomesteadApi.DeathSite beginRecovery(ServerCall call) {
        var site = site(call);
        TRIPS.put(call.her(), new Trip(call.her(), site));
        return site;
    }

    @Fn("Seal exact net gains once near the same death site. This cannot prove ownership.")
    @Example("minecraft.finish_recovery()")
    public static Report finishRecovery(ServerCall call) {
        var trip = trip(call);
        if (!trip.sealed) {
            if (call.her().blockPosition().distSqr(trip.site.pos()) > 144) throw failure("Too far from the death site.");
            gains(trip.before, call.her().getInventory().items).forEach(k -> trip.receipts.add(new Receipt(k)));
            trip.sealed = true;
        }
        return recoveryReport(call);
    }

    @Fn("Last recovery receipts for this session. A receipt can only be attempted once. Check interrupted moves manually.")
    @Example("minecraft.recovery_report()")
    public static Report recoveryReport(ServerCall call) {
        var trip = trip(call);
        var out = new ArrayList<Gain>();
        for (var row : trip.receipts) {
            var sample = row.gain.sample();
            out.add(new Gain(row.entry, HomesteadApi.id(sample.getItem()), Stacks.code(sample, call.her().level().registryAccess()),
                    row.gain.count(), row.attempted, row.returned));
        }
        return new Report(trip.site, trip.sealed, out);
    }

    @Fn("Return one confirmed receipt to an approved single chest or barrel. Never retry a partial or interrupted move.")
    @Example("minecraft.return_recovered(minecraft.recovery_report().items[1].entry,minecraft.place('returns'),true)")
    public static Pending<Integer> returnRecovered(ServerCall call, Return args) {
        if (!args.confirmed()) throw invalid("Ask your owner to confirm the item and destination.");
        var her = call.her();
        Trip trip = trip(call);
        Receipt row = trip.receipts.stream().filter(r -> r.entry.equals(args.entry()) && !r.attempted)
                .findFirst().orElseThrow(() -> failure("Unknown or already attempted recovery receipt."));
        var sample = row.gain.sample();
        int baseline = count(trip.before, sample);
        int amount = row.gain.count();
        var exact = Stacks.Which.exactly(sample);
        HomesteadApi.ensureLoaded(her, args.chest());
        var container = PlaceBook.blockIdAt(her.level(), args.chest());
        var box = OrderApi.box(her, args.chest(), container);
        int stored = OrderApi.contents(box, sample);
        var move = Move.put(exact, amount, null, null);
        var check = new Deed((menu, worker) -> {
            if (worker != her || trip(call) != trip || row.attempted
                    || OrderApi.box(worker, args.chest(), container) != box || OrderApi.contents(box, sample) != stored
                    || Stacks.pick(worker.getInventory(), exact).map(Stacks.Pick::count).orElse(0) != baseline + amount) {
                throw failure("Recovery stock or destination changed. Inspect it manually.");
            }
            // 一旦允许搬运，即使玩家中断任务，也不能凭旧凭据重复交付。
            row.attempted = true;
            return null;
        });
        var verify = new Deed((menu, worker) -> {
            if (worker != her || trip(call) != trip || move.moved().count() != amount
                    || OrderApi.box(worker, args.chest(), container) != box || OrderApi.contents(box, sample) != stored + amount
                    || Stacks.pick(worker.getInventory(), exact).map(Stacks.Pick::count).orElse(0) != baseline) {
                throw failure("Recovery transfer not confirmed. Compare chest and inventory manually.");
            }
            row.returned = true;
            return null;
        });
        return Stations.at(call, args.chest(), ChestMenu.class, "container", List.of(check, move, verify), () -> amount);
    }
}
