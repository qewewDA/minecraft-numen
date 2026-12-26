package com.dwinovo.numen.api.client.command;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.agent.loop.Hold;
import com.dwinovo.numen.api.agent.loop.Program;
import com.dwinovo.numen.api.client.agent.ClientCompanions;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.client.agent.NumenRoster;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.program.CallObserver;
import com.dwinovo.numen.api.program.ServerPrograms;
import com.dwinovo.numen.api.script.Modules;
import com.dwinovo.numen.api.sdk.WorkControls;
import com.dwinovo.numen.api.task.CompanionTickDispatcher;
import com.dwinovo.numen.script.ScriptCall;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.UUID;
/** A local single-player session. The plugin observes only when the owner has enabled a mode. */
public final class PartnerCommand implements ChatCommand {
    public static final class Session {
        private volatile boolean enabled, queued;
        private volatile int generation;
        private int ticks;
        // Session local. No observation or background activity is enabled by quick replies.
        private boolean quick=true;
        private int answered;
        public boolean quick() { return quick; }
        public boolean observing() { return enabled; }
        public int answered() { return answered; }
        private String detail="";
        private WorkControls.Partner service; // Server thread only
        private String program;
        public String detail() { return detail; }
    }

    @Override public String name() { return "pal"; }
    @Override public String description() { return tr("title"); }
    @Override public String argHint() { return tr("hint"); }

    private static String tr(String key,Object... args) {
        return net.minecraft.client.resources.language.I18n.get("numen.pal."+key,args);
    }

    @Override public String run(CompanionView view,String args) {
        String text=args==null?"":args.strip();
        if (view==null) return LocalReport.tr("unavailable");
        if (text.length()>180 || text.codePoints().anyMatch(Character::isISOControl)) return tr("invalid");
        if (text.equals("停止") || text.equals("关闭") || text.equalsIgnoreCase("off")) {
            stop(view); return tr("stopped");
        }
        if (!view.hasBrain() || view.status().hold()==Hold.EXTERNAL) return LocalReport.tr("unavailable");
        switch (text.toLowerCase(java.util.Locale.ROOT)) {
            case "快答 开", "quick on", "快答 关", "quick off" -> {
                boolean on = text.endsWith("开") || text.toLowerCase(java.util.Locale.ROOT).endsWith(" on");
                if (on && !available(view)) return LocalReport.tr("unavailable");
                view.partner().quick=on;
                return tr(on?"quickOn":"quickOff");
            }
            case "快答","quick" -> {
                return tr(view.partner().quick()?"quickOn":"quickOff");
            }
        }
        if (text.equals("分享") || text.equalsIgnoreCase("share")) {
            if (view.partner().detail.isBlank()) return tr("empty");
            view.localUpdate(view.partner().detail);
            return tr("shared");
        }
        return submit(view,text)?LocalReport.tr("sending"):LocalReport.tr("unavailable");
    }

    /** Only exact, unquoted, text-only private messages. Never enqueue a second model turn. */
    public static String quickTopic(CompanionView view,String text) {
        if (view==null || !view.partner().quick() || !view.hasBrain() || view.status().hold()==Hold.EXTERNAL) return null;
        var provider=WorkControls.get();
        if (provider==null) return null;
        String topic=provider.quickQuestion(text);
        return topic!=null && available(view)?topic:null;
    }

    public static String ask(CompanionView view,String topic) {
        if (topic.startsWith("/pal ") || topic.startsWith("/local ")) return ChatCommands.dispatch(view,topic);
        return submit(view,topic,true)?tr("quickWaiting"):LocalReport.tr("unavailable");
    }

    public static void stop(CompanionView view) {
        Session state=view.partner();
        state.enabled=false; state.queued=false; state.detail=""; state.generation++;
        var mc=Minecraft.getInstance();
        if (mc==null || mc.getSingleplayerServer()==null) return;
        mc.getSingleplayerServer().execute(()->close(state,view.entityUuid()));
    }

    private static void close(Session state,UUID id) {
        if (state.service!=null) state.service.close();
        state.service=null;
        String old=state.program; state.program=null;
        if (old!=null) ServerPrograms.cutOff(id,old,true);
    }

    public static void tick(CompanionView view) {
        var state=view.partner();
        if (!state.enabled || state.queued || ++state.ticks%10!=0) return;
        if (view.status().hold()==Hold.EXTERNAL || !submit(view,null)) stop(view);
    }

    private static boolean available(CompanionView view) {
        var client=Minecraft.getInstance();
        var server=client==null?null:client.getSingleplayerServer();
        return server!=null && !server.isPublished() && client.isSingleplayer() && client.player!=null
                && NumenRoster.instance().entry(view.entityUuid())!=null;
    }

    private static boolean submit(CompanionView view,String command) {
        return submit(view,command,false);
    }

    private static boolean submit(CompanionView view,String command,boolean quick) {
        if (!available(view)) return false;
        var client=Minecraft.getInstance();
        var server=client.getSingleplayerServer();
        var state=view.partner();
        var id=view.entityUuid();
        UUID owner=client.player.getUUID();
        var dimension=client.player.level().dimension();
        int version=state.generation;
        boolean wantsIdle=!view.status().canInterrupt() && view.goal()==null
                && (view.status().hold()==null || command!=null || view.status().hold()==Hold.BLOCKED);
        if (command==null) state.queued=true;
        server.execute(()->{
            if (version!=state.generation) return;
            try {
                var p=server.getPlayerList().getPlayer(owner);
                var her=NumenPlayer.findByUuid(server,id);
                var provider=WorkControls.get();
                if (p==null || her==null || !her.isOwnedByPlayer(owner) || !her.isAlive() || server.isPublished()
                        || her.level()!=p.level() || !dimension.equals(her.level().dimension()) || provider==null
                        || server.getSingleplayerProfile()==null || !owner.equals(server.getSingleplayerProfile().getId())) {
                    close(state,id);
                    show(client,server,view,version,null,Component.translatable("numen.local.unavailable"),false);
                    return;
                }
                if (state.service==null) state.service=provider.partner();
                if (state.service==null) throw new IllegalStateException("Companion module unavailable");
                var service=state.service;
                if (quick) {
                    var text=service.answer(p,her,command);
                    if (text==null) throw new IllegalArgumentException();
                    show(client,server,view,version,service,text,true);
                    return;
                }
                boolean idle=wantsIdle && p.isAlive() && !p.isSpectator() && state.program==null && !ServerPrograms.running(id)
                        && CompanionTickDispatcher.currentTaskFor(id)==null && CompanionTickDispatcher.holdOf(her)==null;
                if (command!=null && state.program!=null) {
                    show(client,server,view,version,service,Component.translatable("numen.pal.busy"),false);
                    return;
                }
                var reply=command==null?service.observe(p,her,idle):service.command(p,her,command,idle);
                if (reply==null) return;
                show(client,server,view,version,service,reply.text(),false);
                if (reply.program()==null || !idle || version!=state.generation) return;
                String token=Program.newId();
                state.program=token;
                var req=new ServerPrograms.Request(token,reply.program(),"Owner companion activity",Modules.of(id),true);
                ServerPrograms.run(her,id,owner,req,LocalCommand.SERVER_ONLY,CallObserver.NONE,()->{},result->{
                    if (!token.equals(state.program) || version!=state.generation) return;
                    state.program=null;
                    var receipt=service.finished(result.ending().status()==ScriptCall.Status.OK,result.returned());
                    show(client,server,view,version,service,receipt,false);
                });
            } catch (IllegalArgumentException invalid) {
                if (command==null) close(state,id);
                show(client,server,view,version,state.service,
                        Component.translatable("numen.pal.invalid"),false);
            } catch (RuntimeException ex) {
                close(state,id);
                Constants.LOG.warn("[numen-pal] companion activity stopped",ex);
                show(client,server,view,version,null,Component.translatable("numen.local.failed"),false);
            } finally {
                if (version==state.generation) state.queued=false;
            }
        });
        return true;
    }

    private static void show(Minecraft mc,MinecraftServer server,CompanionView view,int generation,WorkControls.Partner service,
                             Component detail,boolean quick) {
        boolean enabled=service!=null && service.observing();
        mc.execute(()->{
            var state=view.partner();
            if (generation!=state.generation || mc.getSingleplayerServer()!=server || mc.player==null
                    || ClientCompanions.get(view.entityUuid()).orElse(null)!=view) return;
            state.enabled=enabled;
            if (detail==null) return;
            if (quick && state.answered<Integer.MAX_VALUE) state.answered++;
            state.detail=detail.getString();
            var message=quick?Component.translatable("numen.pal.quickReply",detail)
                    :Component.translatable("numen.local.reply",NumenRoster.instance().name(view.entityUuid()),detail);
            if (mc.screen instanceof com.dwinovo.numen.api.client.screen.NumenScreen screen
                    && screen.partnerReply(view.entityUuid(),message.getString())) return;
            mc.player.displayClientMessage(message,false);
        });
    }
}
