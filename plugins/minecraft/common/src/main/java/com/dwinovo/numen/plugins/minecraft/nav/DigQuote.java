package com.dwinovo.numen.plugins.minecraft.nav;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.plugins.minecraft.pathing.api.Snapshots;
import com.dwinovo.numen.plugins.minecraft.pathing.drive.LiveWorld;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.CostModel;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.DigRules;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Edit;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Permit;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.Reason;
import com.dwinovo.numen.plugins.minecraft.pathing.plan.WorldView;
import com.dwinovo.numen.plugins.minecraft.pathing.spec.RouteSpec;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 她挖一格:挖不挖得成、要付多少——与寻路给路上一格定价是同一个成本模型({@link CompanionPorts},此刻的身体、权限快照、
 * 垫路料、附近的生物),同一套挖掘规则。挑目标的活(挖矿)按它给每一格定价,不另算一份挖多久、许不许。
 *
 * <p>在世界所在的线程上取,读活世界;身体与权限变了就再取一份。
 */
public final class DigQuote {

    private final CostModel model;
    private final WorldView world;

    private DigQuote(CostModel model, WorldView world) {
        this.model = model;
        this.world = world;
    }

    /** 按 {@code spec} 与她此刻的身体、端口给挖掘定价。 */
    public static DigQuote of(NumenPlayer player, RouteSpec spec) {
        return of(player, spec, pos -> com.dwinovo.numen.api.permission.Action.DigPurpose.TARGET);
    }

    public static DigQuote of(NumenPlayer player, RouteSpec spec,
                              java.util.function.Function<BlockPos, com.dwinovo.numen.api.permission.Action.DigPurpose> purpose) {
        return new DigQuote(CompanionPorts.model(player, spec, purpose), new LiveWorld(player.serverLevel()));
    }

    /** 用已有的成本模型与世界视图构造报价器(供无头测试或复用模型)。 */
    public static DigQuote of(CostModel model, WorldView world) {
        return new DigQuote(model, world);
    }

    /**
     * 单次 {@link CostModel#admitDig} 完成准入、是否要问主人、价钱与拒绝理由的计算。
     * 价钱按站着挖、眼睛不在水里算。
     */
    public Quote inspect(BlockPos pos, BlockState state) {
        return toQuote(model.admitDig(world, pos, state), pos, state);
    }

    /**
     * 同 {@link #inspect},并在拒绝时一并带回 {@link NavText#refused} 文案,避免寻路去处再调用一次 {@code admitDig}。
     */
    public Inspection inspectDetailed(BlockPos pos, BlockState state) {
        CostModel.Admission admission = model.admitDig(world, pos, state);
        Quote quote = toQuote(admission, pos, state);
        String refusedText = admission.ok() ? null : NavText.refused(admission.refused(), admission.detail());
        return new Inspection(quote, refusedText);
    }

    private Quote toQuote(CostModel.Admission admission, BlockPos pos, BlockState state) {
        if (!admission.ok()) {
            boolean breakable = admission.refused() == Reason.DENIED;
            Object refusal = breakable ? admission.detail() : null;
            return new Quote(breakable, false, Double.POSITIVE_INFINITY, refusal);
        }
        boolean asks = admission.permit() instanceof Permit.Ask;
        double cost = model.digCost(new Edit.Dig(pos, state, admission.permit(), false, true));
        return new Quote(true, asks, cost, null);
    }

    /**
     * 挖这一格的价钱({@code refusal} 为 null),或挖不成(价钱无穷,{@code refusal} 是许可给的理由;规格禁的、物理上挖不了的
     * 为 null)。价钱按站着挖、眼睛不在水里算。
     */
    public Price price(BlockPos pos, BlockState state) {
        Quote quote = inspect(pos, state);
        return new Price(quote.cost(), quote.refusal());
    }

    /**
     * 这一格挖不挖得成:规格的按位置与按种类禁令、物理上挖不挖得了(挖不动、贴着流体、顶着落沙、世界边界外)。许可不许的
     * 也算挖得成——那是动手时权限层的事,价钱是无穷。
     */
    public boolean breakable(BlockPos pos, BlockState state) {
        CostModel.Admission admission = model.admitDig(world, pos, state);
        return admission.ok() || admission.refused() == Reason.DENIED;
    }

    /** 挖这一格要先问主人(规格把要问的格算能走,价钱已经乘了倍数)。 */
    public boolean asks(BlockPos pos, BlockState state) {
        CostModel.Admission admission = model.admitDig(world, pos, state);
        return admission.ok() && admission.permit() instanceof Permit.Ask;
    }

    /** 按这份规格挖这一格为什么不行(回执里的说法);挖得了为 null。 */
    public String whyNot(BlockPos pos) {
        CostModel.Admission admission = model.admitDig(world, pos, world.getBlockState(pos));
        return admission.ok() ? null : NavText.refused(admission.refused(), admission.detail());
    }

    /**
     * 这一格物理上处置得了:挖得动、不贴着流体、不顶着落沙、在世界边界里——只问挖掘规则,不问规格与许可,与她怎么走过去
     * 无关。
     */
    public static boolean physicallyDiggable(ServerPlayer player, BlockPos pos) {
        LiveWorld world = new LiveWorld(player.serverLevel());
        return DigRules.check(world, Snapshots.of(player), pos, world.getBlockState(pos)) == null;
    }

    /**
     * 挖一格的单次评估结果。
     *
     * @param breakable 规格与物理上是否挖得成(许可拒绝仍为 true,价钱无穷)
     * @param asks      是否要先问主人
     * @param cost      价钱;挖不成是无穷
     * @param refusal   挖不成是因为许可不许时,许可给的理由(权限层的裁决);否则为 null
     */
    public record Quote(boolean breakable, boolean asks, double cost, Object refusal) {}

    /**
     * 带拒绝文案的单次评估结果。
     *
     * @param quote       单次评估
     * @param refusedText 拒绝时的说明;准入时为 null
     */
    public record Inspection(Quote quote, String refusedText) {}

    /**
     * 挖一格的报价。
     *
     * @param cost    价钱;挖不成是无穷
     * @param refusal 挖不成是因为许可不许时,许可给的理由(权限层的裁决);否则为 null
     */
    public record Price(double cost, Object refusal) {}
}
