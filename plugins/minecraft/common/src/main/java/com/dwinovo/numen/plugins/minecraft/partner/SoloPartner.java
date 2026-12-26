package com.dwinovo.numen.plugins.minecraft.partner;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.sdk.WorkControls;
import com.dwinovo.numen.api.sdk.WorkControls.Reply;
import com.dwinovo.numen.api.task.CompanionTickDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.gameevent.GameEvent;

import java.util.*;

import static com.dwinovo.numen.plugins.minecraft.partner.Briefing.*;
import com.dwinovo.numen.plugins.minecraft.partner.Attention.Activity;

/** Only the local owner can arm a session. A saved lesson is data, never a standing order. */
public final class SoloPartner implements WorkControls.Partner {
    private enum Mode { OFF, WATCH, HELP, COMPANY, FREE }
    private Mode mode=Mode.OFF;
    private Attention attention=new Attention();
    private Activity activity=Activity.IDLE;
    private final Witness feed=new Witness();
    private Daybook book;
    private String dimension="", automatic="", lastNotice="", preview="", pending="";
    private BlockPos last, base;
    private final List<BlockPos> trail=new ArrayList<>();
    private Lessons teaching;
    private Supplies.Deposit previewDeposit;
    private BenchPlan quote;
    private BenchPlan.Product making;
    private long quotedAt;
    private long nextTalk, nextWalk, nextWork, previewEnd, nextEvent, lastTick, today;
    private int failures, diamonds=-1, travelSteps, returnIndex=-1, lights;
    private long nextLight;
    private boolean lighting, noticedWish;
    private boolean walking, wasAlive=true;

    @Override public boolean observing() { return mode!=Mode.OFF; }

    @Override public Component answer(ServerPlayer owner,NumenPlayer her,String question) {
        // 自然语言路径只接受这些只读操作，不经通用的行动分发，也不进入 Lua。
        setup(owner,her);
        return switch (question) {
            case "plan" -> plan(owner,her,activity,book);
            case "pack" -> Supplies.pack(owner,her);
            case "armor" -> Supplies.armor(owner,her);
            case "recap" -> recap(book);
            case "diary" -> diary(book,1);
            case "places","list","route","nether","adventure" -> command(owner,her,question,false).text();
            case "where" -> location(owner,her,book,"");
            default -> {
                if (question.startsWith("count ")) yield Supplies.totals(owner,her,question.substring(6));
                if (question.startsWith("where ")) yield location(owner,her,book,question.substring(6));
                if (question.startsWith("materials ")) yield command(owner,her,question,false).text();
                yield null;
            }
        };
    }
    @Override public void close() {
        mode=Mode.OFF;
        lighting=noticedWish=false; lights=0; returnIndex=-1; nextLight=0;
        automatic=""; pending=""; preview="";
        previewDeposit=null; quote=null; making=null;
        teaching=null; base=last=null; feed.close(); trail.clear(); dimension="";
        failures=0; travelSteps=0; lastNotice=""; nextWalk=nextWork=nextTalk=nextEvent=0;
        diamonds=-1; walking=false; attention=new Attention(); activity=Activity.IDLE;
    }
    private void setup(ServerPlayer owner,NumenPlayer her) {
        book=Daybook.of(her);
        lastTick=owner.level().getGameTime();
        today=day(owner);
        if (quote!=null && (lastTick<quotedAt || lastTick-quotedAt>1200 || !owner.isAlive()
                || owner.isSpectator() || owner.distanceToSqr(her)>32*32)) quote=null;
        if (!dimension.equals(dim(owner))) {
            quote=null; automatic=""; teaching=null; preview=""; base=last=owner.blockPosition(); dimension=dim(owner);
            returnIndex=-1; lights=0;
            trail.clear(); attention=new Attention(); activity=Activity.IDLE; travelSteps=0; diamonds=-1;
        }
    }
    private void note(String kind,String detail,BlockPos pos) {
        book.record(today,kind,detail,dimension,pos);
    }
    private Reply say(String key,Object... args) { return new Reply(tr(key,args)); }
    private static void need(boolean condition) { if (!condition) throw new IllegalArgumentException(); }
    private static boolean safeToWork(NumenPlayer her) {
        return her.getHealth()>her.getMaxHealth()/2 && her.getFoodData().getFoodLevel()>6 && her.onGround()
            && !her.isPassenger() && !her.isInWater() && !her.isOnFire() && !her.isInLava() && !her.isSleeping()
            && her.level().getEntitiesOfClass(Mob.class,her.getBoundingBox().inflate(8),
                    m->m instanceof Enemy && m.isAlive()).isEmpty();
    }
    private void start(ServerPlayer owner,Mode selected) {
        close(); mode=selected; dimension=dim(owner);
        base=last=owner.blockPosition(); trail.add(base);
        feed.subscribe(owner); wasAlive=owner.isAlive();
        nextTalk=lastTick+100; nextWalk=lastTick+40; nextWork=lastTick+100;
    }
    private String key() { return mode.name().toLowerCase(Locale.ROOT); }
    private String event() { return activity.name().toLowerCase(Locale.ROOT); }

    @Override public Reply command(ServerPlayer owner,NumenPlayer her,String request,boolean idle) {
        setup(owner,her);
        var words=request.strip().split("\\s+",2);
        var cmd=words[0].toLowerCase(Locale.ROOT);
        var arg=words.length==1 ? "" : words[1].strip();
        switch (cmd) {
            case "help","帮助": return say("help");
            case "off","停止","关闭": close(); return say("stopped");
            case "watch","观察","company","陪伴","helping","默契","free","自由": {
                Mode m=switch(cmd) {
                    case "watch","观察" -> Mode.WATCH;
                    case "company","陪伴" -> Mode.COMPANY;
                    case "free","自由" -> Mode.FREE;
                    default -> Mode.HELP;
                };
                need(arg.isEmpty());
                start(owner,m);
                return say("active",tr("mode."+key()));
            }
            case "diary","日记": return new Reply(diary(book,arg.isEmpty()?1:Integer.parseInt(arg)));
            case "note","记下","progress","进展": {
                need(Daybook.text(arg));
                boolean progress=cmd.equals("progress")||cmd.equals("进展");
                if (progress && book.dream.isEmpty()) return say("noGoal");
                note(progress?"progress":"note",arg,owner.blockPosition());
                return new Reply(diary(book,1));
            }
            case "edit","改写","erase","删日记": {
                var pair=arg.split("\\s+",2);
                int id=Integer.parseInt(pair[0]);
                var e=book.history.stream().filter(a->a.id()==id).findFirst().orElseThrow(IllegalArgumentException::new);
                if (cmd.equals("edit")||cmd.equals("改写")) {
                    need(pair.length==2 && Daybook.text(pair[1]));
                    book.history.set(book.history.indexOf(e),new Daybook.Entry(e.id(),e.day(),"note",pair[1],e.dim(),e.at()));
                } else { need(pair.length==1); book.history.remove(e); }
                book.setDirty();
                return new Reply(diary(book,1));
            }
            case "goal","目标": {
                if (arg.isEmpty()) return book.dream.isEmpty()?say("noGoal"):say("dream",book.dream);
                need(Daybook.text(arg));
                book.dream=arg.equals("-")?"":arg; book.setDirty();
                if (book.dream.isEmpty()) return say("removed");
                note("goal",book.dream,owner.blockPosition());
                return say("dream",book.dream);
            }
            case "喜欢","wish": {
                need(Daybook.text(arg)); book.wish=arg.equals("-")?"":arg; noticedWish=false; book.setDirty();
                return book.wish.isEmpty()?say("removed"):say("wish",book.wish);
            }
            case "安静","quiet","normal","普通","talk","健谈": {
                book.volume=switch(cmd) { case "quiet","安静" -> 0; case "talk","健谈" -> 2; default -> 1; };
                book.setDirty(); return say("volume",tr("vol"+book.volume));
            }
            case "where","坐标": return new Reply(location(owner,her,book,arg));
            case "remember","mark","标记": {
                if (cmd.equals("remember") && book.marks.containsKey(arg)) return say("marked",arg);
                book.mark(arg,dimension,owner.blockPosition());
                note("mark",arg,owner.blockPosition());
                return say("saved",arg,dimension,at(owner.blockPosition()));
            }
            case "忘地点","unmark": {
                need(book.marks.remove(arg)!=null); book.setDirty(); return say("removed");
            }
            case "places","地点": {
                var results=new ArrayList<Component>();
                for (var entry:book.marks.entrySet()) {
                    if (!entry.getKey().contains(arg)) continue;
                    var loc=entry.getValue();
                    results.add(tr("saved",entry.getKey(),loc.dim(),at(loc.pos())));
                    if (results.size()>=8) break;
                }
                return results.isEmpty()?say("empty"):new Reply(line(results));
            }
            case "light","照明": {
                if (arg.equals("-")) { lights=0; return say("removed"); }
                if (mode!=Mode.HELP || !arg.equals("8")) return say("lightHelp");
                lights=8; return say("lights",lights);
            }
            case "reset","新路线": {
                need(observing()); returnIndex=-1; trail.clear(); return say("reset");
            }
            case "route","足迹": {
                if (trail.isEmpty()) return say("empty");
                var lines=new ArrayList<Component>();
                for (int i=trail.size()-1;i>=0 && lines.size()<6;i--) lines.add(tr("waypoint",i+1,at(trail.get(i))));
                return new Reply(line(lines));
            }
            case "lead","带路","back","回程": {
                if (!idle || !safeToWork(her)) return say("busy");
                boolean back=cmd.equals("back")||cmd.equals("回程");
                BlockPos dest;
                if (back) {
                    if (trail.size()<2) return say("empty");
                    int i=previous(trail,returnIndex,her.blockPosition());
                    if (i<0) return say("home");
                    dest=trail.get(i);
                    returnIndex=i;
                } else {
                    var mark=book.marks.get(arg);
                    if (mark==null || !dimension.equals(mark.dim())) return say("elsewhere");
                    dest=mark.pos();
                }
                if (!Lessons.near(her,owner,dest) || !safe(her,dest)) return say("blocked",at(dest));
                return move(dest,back?"back":"lead");
            }
            case "nether","下界","adventure","探险":
                return new Reply(line(checklist(owner,her,cmd.equals("nether")||cmd.equals("下界"))));
            case "plan","计划": return new Reply(plan(owner,her,activity,book));
            case "pack","背包": return new Reply(Supplies.pack(owner,her));
            case "count","查物": return new Reply(Supplies.totals(owner,her,arg));
            case "armor","铁甲": return new Reply(Supplies.armor(owner,her));
            case "recap","复盘": return new Reply(recap(book));
            case "craft","制作": {
                quote=null;
                if (!idle || !safeToWork(her) || teaching!=null || !pending.isEmpty()) return say("busy");
                var q=BenchPlan.quote(owner,her,BenchPlan.Product.parse(arg));
                quote=q.plan();
                quotedAt=lastTick;
                preview="";
                return new Reply(q.text());
            }
            case "cancel","取消制作": {
                need(arg.isEmpty());
                quote=null;
                return say("cancelled");
            }
            case "confirm","确认制作": {
                need(arg.isEmpty());
                var approved=quote;
                quote=null; // Successful or not, this approval cannot be retried unattended.
                if (approved==null) return say("noQuote");
                if (!idle || !safeToWork(her) || teaching!=null || !pending.isEmpty()) return say("busy");
                var current=BenchPlan.quote(owner,her,approved.product());
                if (current.plan()==null) return new Reply(current.text());
                if (!approved.equals(current.plan())) return say("quoteChanged");
                making=approved.product();
                pending=making.id; walking=false; last=her.blockPosition();
                return new Reply(tr("running",making.title()),approved.script());
            }
            case "materials","备料": {
                var lesson=book.lessons.get(arg); need(lesson!=null);
                if (!dimension.equals(lesson.dim())) return say("elsewhere");
                return new Reply(line(Supplies.materials(her,lesson)));
            }
            case "teach","教学": {
                need(Daybook.name(arg));
                if (book.lessons.containsKey(arg)) return say("exists");
                if (book.lessons.size()>=16) return say("limit");
                start(owner,Mode.WATCH);
                teaching=new Lessons(owner,arg);
                return say("learning",arg);
            }
            case "finish","学会": {
                if (teaching==null) return say("noDemo");
                consume(owner,her);
                var lesson=teaching; teaching=null;
                if (lesson==null) return say("tooMuch");
                try {
                    var saved=lesson.finish(owner); book.learn(lesson.name,saved);
                    note("learn",lesson.name,owner.blockPosition());
                    return say("learned",lesson.name,tr("skill."+saved.type()),saved.cells().size());
                } catch(IllegalArgumentException notClear) { return say("unclear"); }
            }
            case "list","技能": {
                var result=new ArrayList<Component>();
                book.lessons.forEach((name,l)->result.add(tr("learned",name,tr("skill."+l.type()),l.cells().size())));
                return result.isEmpty()?say("empty"):new Reply(line(result));
            }
            case "forget","忘记","rename","改名": {
                var pair=arg.split("\\s+",2);
                var old=book.lessons.get(pair[0]);
                need(old!=null);
                if (cmd.equals("rename") || cmd.equals("改名")) {
                    need(pair.length==2 && Daybook.name(pair[1]) && !book.lessons.containsKey(pair[1]));
                    book.lessons.put(pair[1],old);
                } else need(pair.length==1);
                book.lessons.remove(pair[0]); book.setDirty(); automatic=""; preview="";
                return say("updated");
            }
            case "preview","预览","do","执行": {
                quote=null;
                String[] parts=arg.split("\\s+");
                need(parts.length==1 || parts.length==4);
                var lesson=book.lessons.get(parts[0]); need(lesson!=null);
                if (!dimension.equals(lesson.dim())) return say("elsewhere");
                BlockPos anchor=parts.length==4?new BlockPos(Integer.parseInt(parts[1]),Integer.parseInt(parts[2]),Integer.parseInt(parts[3])):null;
                if (anchor!=null) need(anchor.getX()>-30000000 && anchor.getX()<30000000 && anchor.getZ()>-30000000
                        && anchor.getZ()<30000000 && !owner.level().isOutsideBuildHeight(anchor));
                if (cmd.equals("preview")||cmd.equals("预览")) {
                    if (lesson.type().equals("sort")) need(anchor==null);
                    if (lesson.type().equals("craft") && anchor==null) return say("bench");
                    var cells=lesson.type().equals("craft")?List.of(new Daybook.Cell(anchor,lesson.cells().get(0).block())):Lessons.translated(lesson,anchor);
                    var result=new ArrayList<Component>();
                    result.add(tr("review",tr("skill."+lesson.type()),arg));
                    result.addAll(Supplies.materials(her,lesson));
                    previewDeposit=lesson.type().equals("sort")?Supplies.deposit(her,lesson):null;
                    for (var c:cells) result.add(tr("cell",c.block(),at(c.pos())));
                    preview=arg; previewEnd=lastTick+1200;
                    return new Reply(line(result));
                }
                if (!idle || !safeToWork(her) || teaching!=null) return say("busy");
                if (lastTick>previewEnd || !preview.equals(arg)) return say("first",arg);
                preview="";
                if (lesson.type().equals("sort")) {
                    var current=Supplies.deposit(her,lesson);
                    if (current.keep()<0) return say("noRule");
                    if (!current.equals(previewDeposit)) return say("ruleChanged");
                    if (current.put()==0) return say("skip");
                }
                if (lesson.type().equals("craft")) {
                    try {
                        com.dwinovo.numen.plugins.minecraft.home.OwnerActions.checkMaterials(her,
                                Supplies.resolve(lesson.cells().get(0).block()));
                    } catch (com.dwinovo.numen.script.ApiError unsafe) { return say("checkCraft"); }
                }
                return run(owner,her,parts[0],lesson,anchor);
            }
            case "daily","日常": {
                if (arg.equals("-")) {automatic=""; return say("removed");}
                var lesson=book.lessons.get(arg);
                if (mode!=Mode.FREE || lesson==null || !lesson.type().equals("farm") || !dimension.equals(lesson.dim())
                        || lesson.cells().stream().anyMatch(c->c.pos().distSqr(base)>36)) return say("farmOnly");
                if (!preview.equals(arg) || lastTick>previewEnd) return say("first",arg);
                preview=""; automatic=arg; failures=0; nextWork=lastTick+40;
                return say("daily",arg);
            }
            case "status","状态","": {
                return status();
            }
            default: return say("help");
        }
    }

    private Reply status() {
        long days=book.history.stream().map(Daybook.Entry::day).distinct().count();
        var favorite=book.practice.entrySet().stream().filter(e->!e.getKey().equals("risk")).max(Map.Entry.comparingByValue());
        var lines=new ArrayList<Component>();
        lines.add(tr("state",tr("mode."+key()),tr("act."+event()),days,tr("vol"+book.volume)));
        favorite.ifPresent(f->lines.add(tr("habit",tr("act."+f.getKey()),f.getValue())));
        if (book.practice.containsKey("risk")) lines.add(tr("caution",book.practice.get("risk")));
        if (!book.dream.isBlank()) lines.add(tr("dream",book.dream));
        if (!book.wish.isBlank()) lines.add(tr("wish",book.wish));
        if (lights>0) lines.add(tr("lights",lights));
        if (!automatic.isEmpty()) lines.add(tr("daily",automatic));
        if (teaching!=null) lines.add(tr("learning",teaching.name));
        lines.add(tr("help"));
        return new Reply(line(lines));
    }

    private void consume(ServerPlayer owner, NumenPlayer her) {
        if (feed.overflow) { teaching=null; feed.overflow=false; }
        while (!feed.changes.isEmpty()) {
            var e=feed.changes.removeFirst();
            if (!e.dimension().equals(dimension) || e.time()<lastTick-40 || her.blockPosition().distSqr(e.pos())>24*24) continue;
            if (teaching!=null) teaching.sample(owner,e);
            if (e.event()==GameEvent.CONTAINER_OPEN) attention.add(Activity.SEARCH,e.time());
            if (e.event()==GameEvent.ENTITY_DAMAGE) attention.add(Activity.COMBAT,e.time());
            if (e.state()==null) continue;
            if (e.event()!=GameEvent.BLOCK_PLACE && e.event()!=GameEvent.BLOCK_DESTROY) continue;
            if (Lessons.CROPS.contains(Lessons.block(e.state()))) attention.add(Activity.FARM,e.time());
            else if (e.event()==GameEvent.BLOCK_PLACE) attention.add(Activity.BUILD,e.time());
            else if (e.state().is(BlockTags.LOGS)) attention.add(Activity.LOG,e.time());
            else if (e.state().is(BlockTags.MINEABLE_WITH_PICKAXE)) attention.add(Activity.MINE,e.time());
        }
    }

    private Reply run(ServerPlayer owner,NumenPlayer her,String name,Daybook.Lesson lesson,BlockPos anchor) {
        String script=Lessons.script(lesson,anchor,her,owner,lesson.type().equals("sort")?previewDeposit:null);
        pending=name; walking=false; last=owner.blockPosition();
        return new Reply(say("running",name).text(),script);
    }

    static int previous(List<BlockPos> path,int start,BlockPos now) {
        int i=start<0?path.size()-1:Math.min(path.size()-1,start);
        while (i>=0 && path.get(i).distSqr(now)<=6) i--;
        return i;
    }

    private Reply move(BlockPos at,String purpose) {
        walking=true; pending=purpose;
        nextWalk=lastTick+100;
        return new Reply(purpose.equals("side")?null:tr("moving",at(at)),
                "minecraft.walk_carefully("+Lessons.xyz(at)+",1); return 1");
    }

    @Override public Component finished(boolean ok,Object result) {
        if (pending.isEmpty()) return null;
        String name=pending; pending="";
        boolean verified=ok && result instanceof Number n && n.intValue()>0;
        if (making!=null) {
            var product=making; making=null;
            int count=verified?((Number)result).intValue():0;
            if (count>product.items.size()) count=0;
            boolean complete=count==product.items.size();
            note(complete?"done":"failed",name+" "+count+"/"+product.items.size(),last);
            return complete?tr("crafted",product.title(),count):tr("partial",product.title(),count,product.items.size());
        }
        if (lighting) {
            lighting=false;
            if (!verified) { lights=0; return tr("lightStop"); }
            lights--;
            return lights==0?tr("lightDone"):null;
        }
        if (walking) {
            walking=false;
            if (verified && name.equals("back") && returnIndex>0) returnIndex--;
            if (!verified) {
                nextWalk=lastTick+400;
                if (name.equals("side")) return null;
                note("failed",name,last);
            }
            if (name.equals("side")) return null;
            return tr(verified?"arrived":"interrupted");
        }
        if (verified) {
            failures=0;
            note("done",name,last);
            return tr("done",name,result);
        }
        if (!ok) {
            note("failed",name,last);
            if (name.equals(automatic)) {
                if (++failures>=3) { automatic=""; return tr("disabled"); }
                nextWork=lastTick+Attention.cooldown(failures);
            }
            return tr("failed",name);
        }
        return name.equals(automatic)?null:tr("skip");
    }

    @Override public Reply observe(ServerPlayer owner,NumenPlayer her,boolean idle) {
        if (!observing()) return null;
        setup(owner,her);
        if (owner.distanceToSqr(her)>32*32 || !owner.isAlive() || owner.isSpectator()) {
            if (!owner.isAlive() && wasAlive) {
                note("death",owner.getGameProfile().getName(),owner.blockPosition());
                book.practice("risk");
            }
            wasAlive=owner.isAlive(); teaching=null; automatic=""; lights=0; preview=""; feed.changes.clear();
            attention=new Attention(); activity=Activity.IDLE;
            return null;
        }
        wasAlive=true;
        consume(owner,her);
        if (teaching!=null) {
            if (lastTick>teaching.until) { teaching=null; return say("unclear"); }
            if (idle && lastTick%40<10) CompanionTickDispatcher.glance(her,owner.getEyePosition());
            return null;
        }
        BlockPos here=owner.blockPosition();
        if (last==null) last=here;
        if (last.distSqr(here)>1024) { trail.clear(); returnIndex=-1; travelSteps=0; }
        if (here.distSqr(last)>=1) travelSteps=Math.min(12,travelSteps+2);
        else travelSteps=Math.max(0,travelSteps-1);
        last=here;
        if (returnIndex<0 && (trail.isEmpty() || trail.get(trail.size()-1).distSqr(here)>=49) && safe(owner,here)) {
            if (trail.size()>=32) trail.remove(0);
            trail.add(here);
        }
        int gems=owner.getInventory().countItem(Items.DIAMOND);
        if (diamonds==0 && gems>0 && book.history.stream().noneMatch(e->e.type().equals("diamond")))
            note("diamond",Integer.toString(gems),here);
        diamonds=gems;
        var before=activity;
        activity=attention.infer(lastTick,travelSteps>=5);
        boolean danger=owner.isOnFire() || owner.isInLava() || owner.getHealth()<=owner.getMaxHealth()*.35f
                || activity==Activity.COMBAT;
        if (danger && lastTick>=nextEvent) {
            note("risk",dimension,here); book.practice("risk"); nextEvent=lastTick+1200;
        } else if (activity!=before && activity!=Activity.IDLE && activity!=Activity.TRAVEL && lastTick>=nextEvent) {
            note("activity",event(),here); book.practice(event()); nextEvent=lastTick+600;
        }
        if (mode==Mode.WATCH || !idle || !pending.isEmpty() || quote!=null || danger || !safeToWork(her)) return null;

        if (mode==Mode.HELP && lights>0 && activity==Activity.MINE && lastTick>=nextLight) {
            nextLight=lastTick+100;
            BlockPos spot=here.relative(owner.getDirection().getOpposite(),2);
            if (her.blockPosition().distSqr(spot)<=8 && !her.blockPosition().equals(spot) && safe(her,spot)
                    && her.level().getMaxLocalRawBrightness(spot)<=7
                    && her.getInventory().items.stream().anyMatch(s->s.is(Items.TORCH) && !s.hasTag())) {
                lighting=true; pending="light";
                return new Reply(null,Lessons.light(spot));
            }
        }
        if (!automatic.isEmpty() && mode==Mode.FREE && lastTick>=nextWork && her.blockPosition().distSqr(base)<=64
                && owner.blockPosition().distSqr(base)<=32*32 && her.level().isDay() && !her.level().isRaining()) {
            nextWork=lastTick+1200;
            var field=book.lessons.get(automatic);
            if (field!=null && field.cells().stream().anyMatch(c->{
                if (!her.level().hasChunkAt(c.pos()) || c.pos().distSqr(her.blockPosition())>12) return false;
                var state=her.level().getBlockState(c.pos());
                return state.getBlock() instanceof net.minecraft.world.level.block.CropBlock crop && crop.isMaxAge(state)
                        && Lessons.block(state).equals(c.block());
            })) return run(owner,her,automatic,field,null);
        }
        if (lastTick%60<10 && her.distanceToSqr(owner)<49 && owner.hasLineOfSight(her))
            CompanionTickDispatcher.glance(her,owner.getEyePosition());
        if (lastTick>=nextWalk && (mode==Mode.COMPANY || mode==Mode.HELP)) {
            double distance=owner.distanceToSqr(her);
            boolean inWay=distance<2.25 || distance<=9 && owner.getLookAngle().dot(her.position().subtract(owner.position()).normalize())>0.75;
            if (distance<=144 && (inWay || distance>25 && activity==Activity.TRAVEL)) {
                var face=owner.getDirection();
                for (Direction side:List.of(face.getClockWise(),face.getCounterClockWise())) {
                    var spot=here.relative(face.getOpposite(),2).relative(side);
                    if (spot.getY()!=her.blockPosition().getY() || !safe(owner,spot)) continue;
                    if (book.history.stream().anyMatch(e->e.type().equals("risk") && dimension.equals(e.dim())
                            && spot.distSqr(e.at())<16)) continue;
                    if (!her.level().noCollision(her,her.getBoundingBox().move(spot.getX()+0.5-her.getX(),
                            spot.getY()-her.getY(),spot.getZ()+0.5-her.getZ()))) continue;
                    return move(spot,"side");
                }
                nextWalk=lastTick+100;
            }
        }
        if (mode==Mode.COMPANY || book.volume==0 || lastTick<nextTalk) return null;
        if (!noticedWish && !book.wish.isBlank() && her.getInventory().items.stream().anyMatch(
                s -> !s.isEmpty() && Lessons.id(s.getItem()).equals(book.wish))) {
            noticedWish=true; nextTalk=lastTick+1200;
            return say("found",book.wish);
        }
        boolean low=food(her)<3 || food(owner)<5;
        boolean dark=activity==Activity.MINE && owner.getInventory().countItem(Items.TORCH)<8;
        // 缺食物时仍应及时提醒矿洞的照明。补给后允许以后再次提醒。
        String signal=dark?"dark":low?"food":event();
        if (signal.equals(lastNotice)) return null;
        if (activity==Activity.IDLE && !low) { lastNotice=""; return null; }
        lastNotice=signal;
        nextTalk=lastTick+(book.volume==2?600:1800);
        if (!low && activity==Activity.BUILD && book.practice.getOrDefault("build",0)>=2)
            return say("snapshot");
        return new Reply(plan(owner,her,activity,book));
    }
}
