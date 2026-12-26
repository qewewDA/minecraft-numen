package com.dwinovo.numen.api.client.command;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.agent.loop.Hold;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.client.agent.ClientCompanions;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.client.agent.NumenRoster;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.program.CallObserver;
import com.dwinovo.numen.api.program.ClientTransport;
import com.dwinovo.numen.api.program.ServerPrograms;
import com.dwinovo.numen.api.script.Modules;
import com.dwinovo.numen.api.sdk.WorkControls;
import com.dwinovo.numen.api.task.CompanionTickDispatcher;
import com.dwinovo.numen.script.ScriptCall;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.UUID;
import java.util.function.Consumer;

import static com.dwinovo.numen.api.client.command.LocalReport.tr;

/** 仅供单机主人选择同伴后调用。只解析固定参数，不把聊天内容交给脚本解释器或模型。 */
public final class LocalCommand implements ChatCommand {
    enum Action { FOLLOW, UNFOLLOW, STOP, TAKE, REFRESH }
    record Request(Action action, String item, int count, BlockPos chest) {}
    private record Answer(String key, LocalReport report, Object... args) {}
    private record Flight(String program, Action action) {}

    /** 和当前座位同生共死。异步结果返回时，座位和程序编号必须仍然匹配。 */
    public static final class State {
        private volatile Flight flight;
        private LocalReport report;
        private int page;
        public LocalReport report() { return report; }
        public int page() { return page; }
        public void advance() {
            if (report != null) page = (page + 1) % report.pages();
        }
    }

    @Override public String name() { return "local"; }
    @Override public String description() { return tr("description"); }
    @Override public String argHint() { return tr("hint"); }

    static Request parse(String args) {
        if (args == null || args.length() > 200) return null;
        String[] words = args.strip().split("\\s+");
        if (words.length == 1) {
            return switch (words[0]) {
                case "follow", "跟随" -> new Request(Action.FOLLOW, null, 0, null);
                case "unfollow", "停止跟随" -> new Request(Action.UNFOLLOW, null, 0, null);
                case "stop", "停止" -> new Request(Action.STOP, null, 0, null);
                case "refresh", "刷新" -> new Request(Action.REFRESH, null, 0, null);
                default -> null;
            };
        }
        if (words.length != 6 || !(words[0].equals("take") || words[0].equals("取物"))) return null;
        String item = words[1];
        if (item.length() > 128 || !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) return null;
        try {
            int count = Integer.parseInt(words[2]), x = Integer.parseInt(words[3]);
            int y = Integer.parseInt(words[4]), z = Integer.parseInt(words[5]);
            if (count < 1 || count > 64 || x <= -30000000 || x >= 30000000 || z <= -30000000 || z >= 30000000
                    || y < -2048 || y > 2047) return null;
            return new Request(Action.TAKE, item, count, new BlockPos(x, y, z));
        } catch (NumberFormatException badNumber) {
            return null;
        }
    }

    @Override public String run(CompanionView view, String args) {
        var req = parse(args);
        if (req == null) return tr("help");
        if (view == null || !view.hasBrain() || view.status().hold() == Hold.EXTERNAL) return tr("unavailable");
        var client = Minecraft.getInstance();
        var server = client == null ? null : client.getSingleplayerServer();
        if (server == null || !client.isSingleplayer() || client.player == null || server.isPublished()
                || NumenRoster.instance().entry(view.entityUuid()) == null) return tr("unavailable");
        UUID owner = client.player.getUUID();
        State state = view.localWork();
        if (req.action == Action.UNFOLLOW) {
            Flight current = state.flight;
            if (current == null || current.action != Action.FOLLOW) return tr("noFollow");
            state.flight = null;
            server.execute(() -> ServerPrograms.cutOff(view.entityUuid(), current.program, true));
            return tr("stopping");
        }
        if (req.action == Action.STOP) {
            Flight current = state.flight;
            state.flight = null;
            view.abort();
            if (current != null) server.execute(() -> ServerPrograms.cutOff(view.entityUuid(), current.program, true));
            return tr("stopping");
        }
        if (state.flight != null || (req.action != Action.REFRESH && (view.status().canInterrupt()
                || view.goal() != null && !view.goal().paused()))) return tr("busy");
        var flight = new Flight(Program.newId(), req.action);
        state.flight = flight;
        String dimension = client.player.level().dimension().location().toString();
        var id = view.entityUuid();
        server.execute(() -> {
            if (state.flight != flight) return;
            Consumer<Answer> deliver = answer -> client.execute(() -> {
                if (state.flight != flight || client.getSingleplayerServer() != server || client.player == null
                        || ClientCompanions.get(id).orElse(null) != view) return;
                state.flight = null;
                if (answer.report != null) {
                    state.report = answer.report;
                    state.page = 0;
                }
                client.player.displayClientMessage(Component.translatable("numen.local.reply",
                        NumenRoster.instance().name(id), tr(answer.key, answer.args)), false);
            });
            try {
                submit(server, owner, id, dimension, req, flight, deliver);
            } catch (RuntimeException ex) {
                Constants.LOG.warn("[numen-local] local action could not start", ex);
                deliver.accept(new Answer("failed", null));
            }
        });
        return tr("sending");
    }

    /** 这些固定程序只使用服务端函数，客户端反向调用没有入口。 */
    static final ClientTransport SERVER_ONLY = new ClientTransport() {
        @Override public void request(ClientTransport.Request request, Consumer<String> done) {
            throw new IllegalStateException("local controls only support server calls");
        }
        @Override public void cancel(String callId) {}
    };

    private static void submit(MinecraftServer server, UUID owner, UUID id, String dimension, Request req,
                               Flight flight, Consumer<Answer> deliver) {
        var her = NumenPlayer.findByUuid(server, id);
        var player = server.getPlayerList().getPlayer(owner);
        var scripts = WorkControls.get();
        if (server.isPublished() || scripts == null || her == null || player == null || !her.isOwnedByPlayer(owner)
                || !her.isAlive() || her.level() != player.level()
                || !dimension.equals(her.level().dimension().location().toString())) {
            deliver.accept(new Answer("unavailable", null));
            return;
        }
        if (req.action != Action.REFRESH && (ServerPrograms.running(id)
                || CompanionTickDispatcher.currentTaskFor(id) != null || CompanionTickDispatcher.holdOf(her) != null)) {
            deliver.accept(new Answer("busy", null));
            return;
        }
        if (req.action == Action.TAKE && (her.level().isOutsideBuildHeight(req.chest)
                || !her.level().hasChunkAt(req.chest) || !her.level().getWorldBorder().isWithinBounds(req.chest))) {
            deliver.accept(new Answer("chest", null));
            return;
        }
        String code = switch (req.action) {
            case FOLLOW -> scripts.follow();
            case TAKE -> scripts.take(req.item, req.count, req.chest.getX(), req.chest.getY(), req.chest.getZ());
            case REFRESH -> scripts.report();
            case STOP, UNFOLLOW -> throw new IllegalArgumentException("stop requires no script");
        };
        var origin = player.blockPosition();
        var pos = her.blockPosition();
        long sampled = System.currentTimeMillis();
        var program = new ServerPrograms.Request(flight.program, code, "Owner control " + req.action,
                Modules.of(id), true);
        ServerPrograms.run(her, id, owner, program, SERVER_ONLY, CallObserver.NONE, () -> {}, result -> {
            try {
                if (result.ending().status() != ScriptCall.Status.OK) {
                    deliver.accept(new Answer("failed", null));
                } else if (req.action == Action.REFRESH) {
                    if (her.level() != player.level() || !dimension.equals(her.level().dimension().location().toString())
                            || !her.isOwnedByPlayer(owner)) deliver.accept(new Answer("unavailable", null));
                    else deliver.accept(new Answer("updated", LocalReport.read(result.returned(), dimension,
                            origin, pos, sampled)));
                } else if (req.action == Action.TAKE) {
                    if (result.returned() instanceof Number n && n.intValue() > 0 && n.intValue() <= req.count) {
                        deliver.accept(new Answer("taken", null, n.intValue(), req.count, req.item));
                    } else deliver.accept(new Answer("failed", null));
                } else deliver.accept(new Answer("ended", null));
            } catch (RuntimeException ex) {
                Constants.LOG.warn("[numen-local] unreadable action report", ex);
                deliver.accept(new Answer("failed", null));
            }
        });
    }
}
