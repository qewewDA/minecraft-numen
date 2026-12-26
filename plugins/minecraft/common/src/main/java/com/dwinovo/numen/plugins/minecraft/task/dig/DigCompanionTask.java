package com.dwinovo.numen.plugins.minecraft.task.dig;

import com.dwinovo.numen.api.permission.GatedAct.Permit;
import com.dwinovo.numen.api.permission.GatedAct.PermitState;
import com.dwinovo.numen.api.task.TaskResult;
import com.dwinovo.numen.script.ErrorKind;
import com.dwinovo.numen.api.area.Cells;
import com.dwinovo.numen.plugins.minecraft.FailureType;
import com.dwinovo.numen.plugins.minecraft.WorkProfile;
import com.dwinovo.numen.plugins.minecraft.act.BlockDigger;
import com.dwinovo.numen.plugins.minecraft.nav.DigQuote;
import com.dwinovo.numen.plugins.minecraft.nav.NavText;
import com.dwinovo.numen.plugins.minecraft.nav.Feet;
import com.dwinovo.numen.plugins.minecraft.task.base.AbstractCompanionTask;
import com.dwinovo.numen.plugins.minecraft.task.move.Arrival;
import com.dwinovo.numen.plugins.minecraft.task.move.Destination;
import com.dwinovo.numen.plugins.minecraft.tools.perception.ScanApi;
import com.dwinovo.numen.api.entity.Harvest;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.sdk.ItemInfo;
import com.dwinovo.numen.plugins.minecraft.pathing.api.Snapshots;
import com.dwinovo.numen.plugins.minecraft.pathing.drive.LiveWorld;
import com.dwinovo.numen.plugins.minecraft.platform.NumenServices;
import com.dwinovo.numen.plugins.minecraft.pathing.search.Goals;
import com.dwinovo.numen.plugins.minecraft.pathing.world.BodyStats;
import com.dwinovo.numen.api.permission.Action;
import com.dwinovo.numen.api.permission.Listing;
import com.dwinovo.numen.api.permission.Verdict;
import com.dwinovo.numen.api.task.Preparation;
import com.dwinovo.numen.api.task.TaskState;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * {@code minecraft.dig}:挖点名的那些格。一条原子命令,对一个名词(点名的几处)做一种意图(挖):
 * <ul>
 *   <li>挖手够得着的——够不够得着与走过去挖一格的寻路目标是同一个判据({@link Goals#reach}:够得着、身体不占着它),中间隔着什么
 *       不问;手边一格都够不着就先走到够得着剩下最多格的地方({@link #walkTo},到达目标是 {@link Arrival#dig}),挖完够得着的再走,
 *       到挖完或真到不了;走到了仍够不着的,回执说还剩几格、最近一格在哪;</li>
 *   <li>挖出来的东西照原版落在地上,这件活不捡:她的手挖出了哪几件由身体记着({@link Harvest}),这件活开一本账,回执里说这一趟
 *       挖出了什么、其中哪几件此刻还在地上;收工前等它们停稳、过了拾取冷却({@link #settle}),交回的位置才是走过去捡得到的
 *       地方。捡是走过去({@code minecraft.walk}),由她的程序写。</li>
 * </ul>
 * 每一格都经她的手(原版挖掘循环外套权限层),用工具、进实际账。掉不掉东西不拦:手里的工具让它掉不出东西的格照挖,回执说有几格
 * 什么都没掉。点名的目标格本身要主人同意时,动手之前问({@link #permit}):要问就站着等主人点头,不许就带着理由收场。
 *
 * <p>受理 = 此刻真能开始:受理之前({@link #preparation})判有没有手够得着、挖得成、许挖的格,或者有没有能走去挖的;都没有
 * 就当场拒,说清楚为什么,没有任务编号。
 */
public final class DigCompanionTask extends AbstractCompanionTask<DigTaskRecord, DigCompanionTask.Dug> {

    /** 找手够得着的格只翻脚下这一圈:交互距离加眼高再多两格,够得着的格不会在它外面。 */
    private static final int REACH_SPAN = 8;

    private final BlockDigger digger;
    /** 给目标定价、判挖不挖得成的成本模型({@link DigTaskRecord#TARGET_SPEC}),每刻按此刻的身体与权限重组。 */
    private DigQuote pricing;

    /** 挖掉了的点名格,按挖掉的先后。 */
    private final Set<BlockPos> dug = new LinkedHashSet<>();
    /** 挖掉了却什么都没掉的点名格有几格。 */
    private int dropless;
    /** 其中要对口工具才掉东西的那几种方块(回执里说的名字),按挖到的先后。 */
    private final Set<String> droplessForTool = new LinkedHashSet<>();
    /** 物理上挖不成的格:挖不动、贴着流体、顶着落沙。 */
    private final Set<BlockPos> ruledOut = new HashSet<>();
    /** 许可不许挖目标时说的理由(最近一格的);没有为 null。 */
    private String deniedWhy;

    /** 正在走去挖的那些格(够不着的);没在走是 null。 */
    private List<BlockPos> walkingTo;
    /** 刚走到:这一趟走完还是挑不出手边的格,就不再走了(走到了够得着剩下最多格的地方,还是挖不了)。 */
    private boolean justWalked;

    /** 正在挖的目标;没有为 null。 */
    private BlockPos digTarget;
    /** 开始挖 {@link #digTarget} 那一刻它是什么方块、账上记了几件掉落物:碎掉时账没动就是这一格什么都没掉。 */
    private BlockState digState;
    private int dropsBefore;

    /** 这件活里她的手挖出来的掉落物(连同走路途中挖的)记在这本账上:开工时开,收尾时收。 */
    private Harvest.Ledger harvest;

    /** 挖完了,在等挖出来的掉落物停下({@link #settle});等了几刻。 */
    private boolean settling;
    private int settleTicks;
    /** 等掉落物停下最多等几刻:落在地上的十来刻就停,漂在水里的停不下来,到这儿就收。 */
    private static final int MAX_SETTLE_TICKS = 40;

    /** 收尾阶段同刻共享的单遍统计快照(供回执文案与返回值共用)。 */
    private ReachSummary closingSummary;
    private long closingSummaryTick = Long.MIN_VALUE;

    public DigCompanionTask(NumenPlayer player, DigTaskRecord record) {
        super(player, record);
        this.digger = new BlockDigger(player);
    }

    /** 球体整点遍历回调(避免每刻分配 {@link Cells#sphere} 与临时 {@link BlockPos})。 */
    @FunctionalInterface
    interface CellVisitor {
        void visit(int x, int y, int z);
    }

    /** 剩余目标与手外目标的单遍统计快照。 */
    record ReachSummary(int left, int beyond, BlockPos nearestBeyond) {}

    private record Picked(BlockPos pos, BlockState state, DigQuote.Quote quote) {}

    /**
     * 按区块坐标 {@code (cx, cz)} 缓存已加载区块,批量读取时只调 {@code getChunkNow} 绝不触发同步加载。
     * 返回 {@code null} 显式表示区块未加载,而不是空气或虚空空气。
     */
    public static final class ChunkCache<C> {
        @FunctionalInterface
        public interface ChunkLookup<C> {
            C getChunkNow(int cx, int cz);
        }

        @FunctionalInterface
        public interface StateReader<C> {
            BlockState read(C chunk, BlockPos pos);
        }

        private final ChunkLookup<C> lookup;
        private final StateReader<C> reader;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        private final Long2ObjectOpenHashMap<C> cache = new Long2ObjectOpenHashMap<>();
        private boolean hasLast;
        private long lastKey;
        private C lastChunk;

        public ChunkCache(ChunkLookup<C> lookup, StateReader<C> reader) {
            this.lookup = lookup;
            this.reader = reader;
        }

        public static ChunkCache<LevelChunk> of(Level level) {
            return new ChunkCache<>(level.getChunkSource()::getChunkNow, LevelChunk::getBlockState);
        }

        public C chunkNow(int cx, int cz) {
            long key = ChunkPos.asLong(cx, cz);
            if (hasLast && key == lastKey) {
                return lastChunk;
            }
            C chunk;
            if (cache.containsKey(key)) {
                chunk = cache.get(key);
            } else {
                chunk = lookup.getChunkNow(cx, cz);
                cache.put(key, chunk);
            }
            hasLast = true;
            lastKey = key;
            lastChunk = chunk;
            return chunk;
        }

        /** 若 {@code (x, z)} 所在区块已加载则返回方块状态;未加载返回 {@code null}。 */
        public BlockState stateIfLoaded(int x, int y, int z) {
            C chunk = chunkNow(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            if (chunk == null) {
                return null;
            }
            cursor.set(x, y, z);
            return reader.read(chunk, cursor);
        }
    }

    /** 遍历以 {@code (hx, hy, hz)} 为中心、欧氏距离平方不超过 {@code radius²} 的全部整点。 */
    static void forEachInSphere(int hx, int hy, int hz, int radius, CellVisitor visitor) {
        int r2 = radius * radius;
        for (int dx = -radius; dx <= radius; dx++) {
            int dx2 = dx * dx;
            int x = hx + dx;
            for (int dy = -radius; dy <= radius; dy++) {
                int dxy2 = dx2 + dy * dy;
                if (dxy2 > r2) {
                    continue;
                }
                int y = hy + dy;
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dxy2 + dz * dz > r2) {
                        continue;
                    }
                    visitor.visit(x, y, hz + dz);
                }
            }
        }
    }

    /** 用 double 计算整数坐标差的距离平方,防止极端坐标溢出。 */
    static double distSqr(int ax, int ay, int az, int bx, int by, int bz) {
        double dx = (double) ax - bx;
        double dy = (double) ay - by;
        double dz = (double) az - bz;
        return dx * dx + dy * dy + dz * dz;
    }

    /** 对剩余目标集合做单遍 O(N) 聚合,不排序、不分配列表;等距时保留先遍历到的一格。 */
    static ReachSummary summarize(Iterable<BlockPos> remaining, BlockPos origin, Predicate<BlockPos> inReach) {
        int left = 0;
        int beyond = 0;
        BlockPos nearest = null;
        double nearestDist = Double.POSITIVE_INFINITY;
        int ox = origin.getX();
        int oy = origin.getY();
        int oz = origin.getZ();
        for (BlockPos cell : remaining) {
            left++;
            if (!inReach.test(cell)) {
                beyond++;
                double d = distSqr(cell.getX(), cell.getY(), cell.getZ(), ox, oy, oz);
                if (nearest == null || d < nearestDist) {
                    nearest = cell.immutable();
                    nearestDist = d;
                }
            }
        }
        return new ReachSummary(left, beyond, nearest);
    }

    /**
     * 受理之前:按此刻的身体与权限定价,看手够得着的格里有没有挖得成、许挖的;没有就看够不着的格里有没有能走去挖的
     * (走路的到达目标编得成)。有就受理;都没有就当场拒,说的是开工后收工时同一句话。
     */
    @Override
    protected Preparation preparation() {
        quote();
        if (next() != null) {
            return Preparation.READY;
        }
        List<BlockPos> beyond = beyondReach(false);
        if (!beyond.isEmpty()) {
            try {
                Destination.of(player, Arrival.dig(beyond), Feet.cell(player));
                return Preparation.READY;
            } catch (IllegalArgumentException cannot) {
                ReachSummary summary = summarizeReach();
                return Preparation.refused(TaskResult.fail(ErrorKind.FAILED,
                        nothingHere(true, summary) + " " + cannot.getMessage(), null, value(summary)));
            }
        }
        ReachSummary summary = summarizeReach();
        return Preparation.refused(TaskResult.fail(nothingHereKind(), nothingHere(true, summary), null, value(summary)));
    }

    /** 手边没有可挖的那一刻是哪一类失败:目标本身不许挖是 denied,挖不成是 failed,其余是够不着。 */
    private ErrorKind nothingHereKind() {
        if (deniedWhy != null) {
            return ErrorKind.DENIED;
        }
        if (!ruledOut.isEmpty() || Feet.of(player) == null) {
            return ErrorKind.FAILED;
        }
        return ErrorKind.OUT_OF_REACH;
    }

    /** 一次走去挖最多点名几格(由近及远):寻路的目标也只取最近的这么多。 */
    private static final int MAX_WALK_TARGETS = 64;

    /**
     * 只保留最多 64 个候选,按小节剪枝。先过滤再截断,附近全是禁挖格时仍能找到远处可采集的格。
     * 未加载目标只能作普通走近目标,不能凭未知权限替代手边待征询的目标。到达后的动作另过权限层。
     */
    private List<BlockPos> beyondReach(boolean unaskedOnly) {
        Feet here = Feet.of(player);
        BodyStats stats = here == null ? null : Snapshots.stats(player);
        ChunkCache<LevelChunk> chunks = ChunkCache.of(player.level());
        BlockPos origin = player.blockPosition();
        return r.cells.nearest(origin, MAX_WALK_TARGETS, (x, y, z, seen) -> {
            BlockState state = chunks.stateIfLoaded(x, y, z);
            if (state == null ? unaskedOnly : !DigTaskRecord.wants(seen, state)) {
                return false;
            }
            BlockPos cell = new BlockPos(x, y, z);
            if (ruledOut.contains(cell) || reaches(here, cell, stats)) {
                return false;
            }
            if (state == null) {
                return !dug.contains(cell);
            }
            if (seen == null && !unaskedOnly) {
                return true;
            }
            DigQuote.Quote quote = pricing.inspect(cell, state);
            if (seen != null && quote.refusal() instanceof Verdict denied) {
                denied(origin, cell, denied.reason());
                return false;
            }
            return !unaskedOnly || (quote.breakable() && !quote.asks() && Double.isFinite(quote.cost()));
        });
    }

    private double deniedDistance = Double.POSITIVE_INFINITY;

    private void denied(BlockPos origin, BlockPos cell, String why) {
        double distance = origin.distSqr(cell);
        if (distance < deniedDistance) {
            deniedDistance = distance;
            deniedWhy = why;
        }
    }

    @Override
    protected void onStart() {
        com.dwinovo.numen.plugins.minecraft.Constants.LOG.info("[numen-task] dig start targets={} count={} what={} feet={}",
                r.label, r.count, r.what, player.blockPosition().toShortString());
        harvest = player.harvest().open();
    }

    @Override
    protected TaskState onTick() {
        r.setDug(dug.size());
        if (settling) {
            return settle();
        }
        if (r.count != DigTaskRecord.ALL && dug.size() >= r.count) {
            return settle();
        }
        if (walkingTo != null) {
            return walking();
        }
        // 接着挖正在挖的那一格,锁住它直到碎掉或她站的地方够不着了
        if (digTarget != null) {
            // 这一格送过一次 STOP、方块还在时,它随时可能没了:那一刻它不再"要挖",但那是挖掉了,由鼠标报,不能当"不用挖了"丢掉
            LiveWorld live = new LiveWorld(player.serverLevel());
            if (live.isLoaded(digTarget.getX(), digTarget.getZ()) && (digger.stopSent()
                    || (r.wantsAt(digTarget, live.getBlockState(digTarget)) && reaches(Feet.of(player), digTarget)))) {
                return digProgress(digTarget, digState);
            }
            digger.cancel();
            digTarget = null;
        }
        if (!bodySettled()) {
            // 脚下那一格刚挖掉、正往下落:落定了再从新的站处看(浮在水面上不是在落)
            return TaskState.RUNNING;
        }
        quote();
        Picked picked = next();
        if (picked != null && !justWalked) {
            // 手边这一格要问主人(同一套定价里贵十倍)而别处有不用问的:先走去挖不用问的,不剔除要问的
            List<BlockPos> unasked = picked.quote().asks() ? beyondReach(true) : List.of();
            if (!unasked.isEmpty()) {
                walkingTo = unasked;
                return walking();
            }
        }
        if (picked == null) {
            List<BlockPos> beyond = justWalked ? List.of() : beyondReach(false);
            if (!beyond.isEmpty()) {
                walkingTo = beyond;
                return walking();
            }
            if (dug.isEmpty()) {
                fail(nothingHere(false, captureClosingSummary()) + harvestLine(), FailureType.OUT_OF_REACH);
                return TaskState.FAILED;
            }
            return settle();
        }
        justWalked = false;
        BlockPos target = picked.pos();
        BlockState targetState = picked.state();
        // 动手之前:这一格交给权限层。要问就站着等主人,不许就带着理由收场
        Permit permit = gate().permit(Action.breakBlock(target, targetState, purpose(target)));
        if (permit.state() == PermitState.WAITING) {
            player.controls().stop();
            return TaskState.RUNNING;
        }
        if (permit.state() == PermitState.REFUSED) {
            fail("did not dig " + Listing.coords(target) + ": " + permit.refusal() + "; " + tally() + "." + harvestLine(),
                    FailureType.REFUSED);
            return TaskState.FAILED;
        }
        return digProgress(target, targetState);
    }

    // ---- 收工 ----

    /**
     * 挖完了:等这一趟挖出来、还在地上的掉落物停下再收工。刚挖出来的东西还在弹、在滑,也还在拾取冷却里;交回的 {@code on_ground}
     * 说的是它们停在哪,走到那儿就捡得起来,所以等它们停稳、冷却过了才交。最多等 {@link #MAX_SETTLE_TICKS} 刻。
     */
    private TaskState settle() {
        settling = true;
        if (settleTicks++ < MAX_SETTLE_TICKS && dropsUnsettled()) {
            return TaskState.RUNNING;
        }
        return TaskState.SUCCESS;
    }

    /** 这一趟挖出来的掉落物里还有没停下的:没落地、还在滑(原版判它还要不要挪动的同一个界),或拾取冷却没过。 */
    private boolean dropsUnsettled() {
        for (Harvest.Drop drop : harvest.drops()) {
            ItemEntity item = drop.entity();
            if (item.isRemoved()) {
                continue;
            }
            if (!item.onGround() || item.getDeltaMovement().horizontalDistanceSqr() > 1.0E-5
                    || NumenServices.VANILLA.pickupDelay(item) > 0) {
                return true;
            }
        }
        return false;
    }

    // ---- 走去挖 ----

    /**
     * 走到够得着剩下最多格的地方({@link Arrival#dig} 挑):走完了回来再挖手边够得着的。走不到(没路、被拒、超时)就带着那一趟的
     * 原因收场,挖到的照实交代。
     */
    private TaskState walking() {
        TaskResult walked = walkTo(Arrival.dig(walkingTo));
        if (walked == null) {
            return TaskState.RUNNING;
        }
        walkingTo = null;
        if (!walked.success()) {
            fail(walked.message() + "; " + tally() + "." + harvestLine(), lastFailure());
            return TaskState.FAILED;
        }
        justWalked = true;
        return TaskState.RUNNING;
    }

    // ---- 挑哪一格 ----

    /** 按此刻的身体与权限重组给目标定价的成本模型。 */
    private void quote() {
        deniedWhy = null;
        deniedDistance = Double.POSITIVE_INFINITY;
        pricing = DigQuote.of(player, DigTaskRecord.TARGET_SPEC, this::purpose);
    }

    /** 扫描和矿脉结果带原方块类型,按采集处理。直接指定坐标的开挖仍可在普通区内挖天然地形。 */
    private Action.DigPurpose purpose(BlockPos cell) {
        return r.cells.seenAt(cell) == null ? Action.DigPurpose.TARGET : Action.DigPurpose.HARVEST;
    }

    /** 站在 {@code here} 手够不够得着 {@code cell}(够得着、身体不占着它):与走过去挖它的到达目标是同一个({@link Goals#reach})。 */
    private boolean reaches(Feet here, BlockPos cell) {
        return here != null && reaches(here, cell, Snapshots.stats(player));
    }

    private static boolean reaches(Feet here, BlockPos cell, BodyStats stats) {
        return here != null && here.in(Goals.reach(cell, stats));
    }

    /**
     * 下一格挖哪一格:此刻还要挖、手够得着、挖得成、许挖的格里价钱最低的,一样贵挑近的;一格都没有为 null。挖不成的顺手记账,
     * 回执交代。
     */
    private Picked next() {
        Feet here = Feet.of(player);
        if (here == null) {
            return null;
        }
        BodyStats stats = Snapshots.stats(player);
        BlockPos eye = BlockPos.containing(player.getEyePosition());
        BlockPos node = here.node();
        ChunkCache<LevelChunk> chunks = ChunkCache.of(player.level());
        // 只攒一格。保留同价时眼睛最近、其次脚下最近、最后按原球体 x/y/z 顺序的选择。
        class Choice implements Cells.Visitor {
            Picked best;

            @Override
            public void visit(int x, int y, int z, Cells.Seen seen) {
                BlockState state = chunks.stateIfLoaded(x, y, z);
                if (state == null || !DigTaskRecord.wants(seen, state)) {
                    return;
                }
                BlockPos cell = new BlockPos(x, y, z);
                if (!reaches(here, cell, stats)) {
                    return;
                }
                DigQuote.Quote quote = pricing.inspect(cell, state);
                if (!quote.breakable()) {
                    ruledOut.add(cell);
                } else if (!Double.isFinite(quote.cost())) {
                    denied(node, cell, quote.refusal() instanceof Verdict verdict ? verdict.reason()
                            : "the permission layer does not allow it");
                } else if (best == null || quote.cost() < best.quote().cost()
                        || (quote.cost() == best.quote().cost() && nearer(cell, best.pos(), eye, node))) {
                    best = new Picked(cell, state, quote);
                }
            }
        }
        Choice choice = new Choice();
        if (r.cells.size() <= MAX_WALK_TARGETS) {
            r.cells.forEach((x, y, z, seen) -> {
                if (distSqr(x, y, z, node.getX(), node.getY(), node.getZ()) <= REACH_SPAN * REACH_SPAN) {
                    choice.visit(x, y, z, seen);
                }
            });
        } else {
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            forEachInSphere(node.getX(), node.getY(), node.getZ(), REACH_SPAN, (x, y, z) -> {
                if (r.cells.contains(x, y, z)) {
                    choice.visit(x, y, z, r.cells.seenAt(cursor.set(x, y, z)));
                }
            });
        }
        return choice.best;
    }

    static boolean nearer(BlockPos cell, BlockPos best, BlockPos eye, BlockPos feet) {
        int order = Double.compare(cell.distSqr(eye), best.distSqr(eye));
        if (order == 0) order = Double.compare(cell.distSqr(feet), best.distSqr(feet));
        if (order == 0) order = Integer.compare(cell.getX(), best.getX());
        if (order == 0) order = Integer.compare(cell.getY(), best.getY());
        if (order == 0) order = Integer.compare(cell.getZ(), best.getZ());
        return order < 0;
    }

    /** 单遍 O(N) 统计剩余目标、手外数量与最近手外格;未加载格计入剩余且不读作空气。 */
    private ReachSummary summarizeReach() {
        Feet here = Feet.of(player);
        BodyStats stats = here == null ? null : Snapshots.stats(player);
        BlockPos origin = player.blockPosition();
        int ox = origin.getX();
        int oy = origin.getY();
        int oz = origin.getZ();
        ChunkCache<LevelChunk> chunks = ChunkCache.of(player.level());
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int[] left = {0};
        int[] beyond = {0};
        BlockPos[] nearest = {null};
        double[] nearestDist = {Double.POSITIVE_INFINITY};
        r.cells.forEach((x, y, z, seen) -> {
            BlockState state = chunks.stateIfLoaded(x, y, z);
            if (state != null && !DigTaskRecord.wants(seen, state)) {
                return;
            }
            cursor.set(x, y, z);
            if (state == null && dug.contains(cursor)) {
                return;
            }
            left[0]++;
            if (state == null || here == null || !reaches(here, cursor, stats)) {
                beyond[0]++;
                double d = distSqr(x, y, z, ox, oy, oz);
                if (nearest[0] == null || d < nearestDist[0]) {
                    nearest[0] = cursor.immutable();
                    nearestDist[0] = d;
                }
            }
        });
        return new ReachSummary(left[0], beyond[0], nearest[0]);
    }

    private ReachSummary captureClosingSummary() {
        long now = player.level().getGameTime();
        if (closingSummary == null || closingSummaryTick != now) {
            closingSummary = summarizeReach();
            closingSummaryTick = now;
        }
        return closingSummary;
    }

    // ---- 挖 ----

    /** 挖一刻(挖掘器自己把挖它最快的那件拿到手上);碎掉的那一刻记进挖掉的账,这一格什么都没掉也记下。 */
    private TaskState digProgress(BlockPos pos, BlockState knownState) {
        if (!pos.equals(digTarget)) {
            digTarget = pos.immutable();
            digState = knownState;
            dropsBefore = dropCount();
        }
        switch (digger.digStep(pos, purpose(pos), this::recordAction)) {
            case BROKE -> {
                if (dropCount() == dropsBefore) {
                    dropless++;
                    if (digState.requiresCorrectToolForDrops() && !WorkProfile.of(player).instaBreak()) {
                        droplessForTool.add(NavText.name(digState));
                    }
                }
                digTarget = null;
                dug.add(pos.immutable());
            }
            case REFUSED -> {
                // 动手前放行之后世界变了:权限层或服务端的拒绝就是这件活的结果
                fail("did not dig " + Listing.coords(pos) + ": " + digger.refusal().reason() + "; " + tally() + "."
                        + harvestLine(), FailureType.REFUSED);
                return TaskState.FAILED;
            }
            // 身体被挪开了、这一下没按:放下它,下一刻按此刻站的地方重挑
            case OUT_OF_REACH -> digTarget = null;
            case PROGRESSING -> {
            }
        }
        return TaskState.RUNNING;
    }

    // ---- 回执 ----

    /** 够不着的那一截(以 {@code "; "} 起头):还剩几格够不着、最近一格在哪;都够得着是空串。 */
    private String outOfReach(ReachSummary summary) {
        if (summary.beyond() == 0) {
            return "";
        }
        BlockPos near = summary.nearestBeyond();
        BlockPos feet = player.blockPosition();
        long blocks = Math.round(Math.sqrt(distSqr(feet.getX(), feet.getY(), feet.getZ(),
                near.getX(), near.getY(), near.getZ())));
        return "; " + summary.beyond() + " more cell(s) of " + r.what + " are out of my reach from here, the nearest at "
                + Listing.coords(near) + " about " + blocks + " blocks away";
    }

    /**
     * 手边没有可挖的了(受理时就没有,或开工后一格没挖成)时说的那句话:按缘由——目标本身不许挖、挖不成,或者够得着的
     * 一格都没有;接着是够不着的在哪、下一步怎么写。
     *
     * @param before 受理之前说(还没开工)
     */
    private String nothingHere(boolean before, ReachSummary summary) {
        String head = before ? "I did not start: " : "I dug nothing: ";
        Feet here = Feet.of(player);
        String why;
        if (deniedWhy != null) {
            why = "breaking the requested " + r.what + " is refused: " + deniedWhy;
        } else if (!ruledOut.isEmpty()) {
            BlockPos first = ruledOut.iterator().next();
            String refused = pricing.whyNot(first);
            why = refused != null
                    ? com.dwinovo.numen.plugins.minecraft.task.move.GotoReminders.cantDig(first, NavText.name(new LiveWorld(player.serverLevel()).getBlockState(first)),
                            refused) + (ruledOut.size() > 1 ? " (and " + (ruledOut.size() - 1) + " more)" : "")
                    : ruledOut.size() + " cell(s) of " + r.what + " within my reach can't be broken here (unbreakable, or "
                            + "fluid or loose falling blocks beside them)";
        } else if (here == null) {
            why = "I am not standing anywhere (falling or stuck in a block), so nothing is within reach";
        } else {
            why = "none of the cells of " + r.what + " still to dig is within my reach where I stand";
        }
        return head + why + outOfReach(summary) + leftovers() + ".";
    }

    /** 要挖却没挖成的各因为什么(以 {@code "; "} 起头);都没有是空串。 */
    private String leftovers() {
        return ruledOut.isEmpty() ? "" : "; not dug: " + ruledOut.size() + " can't be broken here";
    }

    /** {@code dug 3 cells of iron_ore}。 */
    private String tally() {
        return "dug " + dug.size() + " cell(s) of " + r.label;
    }

    /**
     * 这一趟挖出了什么那一句(以空格起头):挖出来的各几个,其中此刻还在地上的各几个、怎么捡;挖掉了却什么都没掉的有几格,
     * 其中要对口工具才掉东西的是哪几种、去哪儿看手上这件行不行;一格没挖、什么都没记是空串。和交回的值({@link #value})读的是
     * 同一本账。
     */
    private String harvestLine() {
        if (harvest == null) {
            return "";
        }
        List<DugOut> dropped = dropped();
        if (dropped.isEmpty()) {
            return dug.isEmpty() ? "" : " Nothing dropped." + toolLine();
        }
        StringBuilder out = new StringBuilder(" Dug out: ").append(counts(dropped));
        List<DugOut> lying = lying();
        if (lying.isEmpty()) {
            out.append(", none of it on the ground now.");
        } else {
            out.append(". Of that, on the ground now: ").append(counts(lying))
                    .append(" (each an Item in the result's on_ground; minecraft.walk(item) walks to one and picks it up).");
        }
        if (dropless > 0) {
            out.append(' ').append(dropless).append(" of the cells I dug dropped nothing.").append(toolLine());
        }
        return out.toString();
    }

    /** {@code 3 raw_iron, 2 cobblestone}。 */
    private static String counts(List<DugOut> items) {
        List<String> parts = new ArrayList<>(items.size());
        for (DugOut d : items) {
            String id = d.item();
            parts.add(d.count() + " " + id.substring(id.indexOf(':') + 1));
        }
        return String.join(", ", parts);
    }

    /** 什么都没掉的格里有要对口工具才掉东西的:是哪几种、去哪儿看手上这件行不行(以空格起头);没有是空串。 */
    private String toolLine() {
        if (droplessForTool.isEmpty()) {
            return "";
        }
        return " " + String.join(", ", droplessForTool) + " drops only when dug with a tool that fits it; "
                + "minecraft.block(pos) says whether the one in hand does.";
    }

    /** 账上此刻记了几件掉落物。 */
    private int dropCount() {
        return harvest == null ? 0 : harvest.drops().size();
    }

    /** 这一趟挖出来的,同一样东西合成一笔,按第一次挖到的先后;件数是掉出来那一刻的。 */
    private List<DugOut> dropped() {
        Map<String, Integer> byItem = new LinkedHashMap<>();
        for (Harvest.Drop drop : harvest.drops()) {
            byItem.merge(BuiltInRegistries.ITEM.getKey(drop.item()).toString(), drop.count(), Integer::sum);
        }
        return tallied(byItem);
    }

    /** 其中此刻还在地上的,同一样东西合成一笔:回执里用,件数是地上那几只此刻的。 */
    private List<DugOut> lying() {
        Map<String, Integer> byItem = new LinkedHashMap<>();
        for (ItemInfo item : onGround()) {
            byItem.merge(item.item(), item.count(), Integer::sum);
        }
        return tallied(byItem);
    }

    private static List<DugOut> tallied(Map<String, Integer> byItem) {
        List<DugOut> out = new ArrayList<>(byItem.size());
        byItem.forEach((item, count) -> out.add(new DugOut(item, count)));
        return out;
    }

    /**
     * 这一趟挖出来的掉落物里此刻还在地上的那几只,由近及远,每只是 {@code minecraft.entities} 列它时的那一行。被捡走的、
     * 并进别的一堆的、烧掉的不在里面。
     */
    private List<ItemInfo> onGround() {
        List<ItemInfo> out = new ArrayList<>();
        for (Harvest.Drop drop : harvest.drops()) {
            if (!drop.entity().isRemoved()) {
                out.add(ScanApi.item(player, drop.entity()));
            }
        }
        out.sort(Comparator.comparingDouble(item -> item.entity().distance().orElse(0.0)));
        return out;
    }

    /** 这本账在回执拼之前收口:回执和交回的值都读这一份。 */
    @Override
    protected void closeBooks() {
        if (harvest != null) {
            harvest.close();
        }
        captureClosingSummary();
    }

    @Override
    protected void cleanup() {
        super.cleanup();
        digger.cancel();
        closingSummary = null;
        closingSummaryTick = Long.MIN_VALUE;
    }

    /** 挖出来的一样东西。 */
    @com.dwinovo.numen.api.sdk.Doc("Something the dig dug out.")
    public record DugOut(@com.dwinovo.numen.api.sdk.Doc("The item id, minecraft:raw_iron.") String item,
                          @com.dwinovo.numen.api.sdk.Doc("How many dropped.") int count) {}

    /** {@code minecraft.dig} 交回的值。 */
    @com.dwinovo.numen.api.sdk.Doc("What a dig did.")
    public record Dug(@com.dwinovo.numen.api.sdk.Doc("Cells it dug.") int dug,
                      @com.dwinovo.numen.api.sdk.Doc("Cells of what you gave still to dig.") int left,
                      @com.dwinovo.numen.api.sdk.Doc("Of those, how many your hand does not reach from where you stand.")
                      int outOfReach,
                      @com.dwinovo.numen.api.sdk.Doc("The nearest of those out of reach.") java.util.Optional<BlockPos> nearest,
                      @com.dwinovo.numen.api.sdk.Doc("What it dug out, the walk's digging included: one entry per item, "
                              + "counted as it dropped.") List<DugOut> drops,
                      @com.dwinovo.numen.api.sdk.Doc("Those drops still lying on the ground when it ended, nearest first, "
                              + "each the Item minecraft.entities lists: minecraft.walk(item) walks to one and "
                              + "picks it up.") List<ItemInfo> onGround,
                      @com.dwinovo.numen.api.sdk.Doc("Cells it dug that dropped nothing.") int withoutDrops) {}

    /**
     * 挖了几格、点名的里还剩几格要挖、其中几格站在这儿够不着、够不着里最近的那一格、这一趟挖出了什么与其中还在地上的那几只、
     * 挖掉了却什么都没掉的有几格(和回执那一句同一本账)。
     */
    @Override
    protected Dug value() {
        return value(captureClosingSummary());
    }

    private Dug value(ReachSummary summary) {
        return new Dug(dug.size(), summary.left(), summary.beyond(), java.util.Optional.ofNullable(summary.nearestBeyond()),
                harvest == null ? List.of() : dropped(), harvest == null ? List.of() : onGround(), dropless);
    }

    /** 收工:挖了几格;手边还能挖却因为 {@code count} 停下的说一句;够不着的在哪、怎么去;这一趟挖出了什么。 */
    @Override
    protected String successMessage() {
        String stopped = r.count != DigTaskRecord.ALL && dug.size() >= r.count ? " (the count " + r.count
                + " I was given)" : "";
        return tally() + stopped + outOfReach(captureClosingSummary()) + leftovers() + "." + harvestLine();
    }

    @Override
    protected String timeoutMessage() {
        return "timed out after I " + tally() + outOfReach(captureClosingSummary()) + "." + harvestLine();
    }

    @Override
    protected String cancelledMessage() {
        return "interrupted after I " + tally() + "." + harvestLine();
    }
}
