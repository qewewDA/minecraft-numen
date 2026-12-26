package com.dwinovo.numen.plugins.minecraft.partner;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.plugins.minecraft.act.BlockDigger;
import java.util.*;

final class Briefing {
    static MutableComponent tr(String key,Object... args) {
        return Component.translatable("numen.pal."+key,args);
    }
    static Component line(List<Component> lines) {
        MutableComponent text=Component.empty();
        for (int i=0;i<lines.size();i++) {
            if (i>0) text.append("\n");
            text.append(lines.get(i));
        }
        return text;
    }
    static Component at(BlockPos pos) { return Component.literal(pos.toShortString()); }
    static String dim(ServerPlayer player) { return Lessons.dimension(player); }
    static long day(ServerPlayer owner) { return Math.floorDiv(owner.getServer().overworld().getDayTime(),24000L)+1; }

    static int food(ServerPlayer p) {
        int n=0;
        for (var s:p.getInventory().items) if (s.isEdible() && !s.is(Items.ROTTEN_FLESH)
                && !s.is(Items.SPIDER_EYE) && !s.is(Items.POISONOUS_POTATO) && !s.is(Items.PUFFERFISH))
            n+=s.getCount();
        return n;
    }
    static Component location(ServerPlayer owner,NumenPlayer her,Daybook book,String name) {
        BlockPos origin=owner.blockPosition(), dest=her.blockPosition();
        var rows=new ArrayList<Component>();
        if (name.isEmpty()) rows.add(tr("myPosition",dim(owner),at(origin),at(dest)));
        else {
            Daybook.Mark mark=book.marks.get(name);
            if (mark==null) return tr("unknownPlace",name);
            dest=mark.pos();
            rows.add(tr("saved",name,mark.dim(),at(dest)));
            if (!mark.dim().equals(dim(owner))) { rows.add(tr("elsewhere")); return line(rows); }
        }
        int dx=dest.getX()-origin.getX(), dz=dest.getZ()-origin.getZ();
        rows.add(tr("distance",Math.round(Math.sqrt(origin.distSqr(dest))),dx,dest.getY()-origin.getY(),dz));
        return line(rows);
    }

    record Pack(int meals, int picks, int blocks, int torches, int gold, int ignition) {}

    private static Pack carried(ServerPlayer p) {
        var inv=p.getInventory();
        int pick=0, gold=0, blocks=0;
        for (ItemStack s:inv.items) {
            if (s.is(ItemTags.PICKAXES) && !BlockDigger.worn(s)) pick++;
            if (s.getItem() instanceof ArmorItem a && a.getMaterial()==ArmorMaterials.GOLD && !BlockDigger.worn(s)) gold++;
            if (s.is(Items.COBBLESTONE)||s.is(Items.COBBLED_DEEPSLATE)||s.is(Items.STONE)||s.is(Items.NETHERRACK))
                blocks+=s.getCount();
        }
        for (var s:inv.armor) if (s.getItem() instanceof ArmorItem a && a.getMaterial()==ArmorMaterials.GOLD
                && !BlockDigger.worn(s)) gold++;
        return new Pack(food(p),pick,blocks,inv.countItem(Items.TORCH),gold,
                inv.countItem(Items.FLINT_AND_STEEL)+inv.countItem(Items.FIRE_CHARGE));
    }

    private static void missing(List<Component> result,String key,int have,int goal,int spare) {
        if (have>=goal) return;
        var row=tr(key,have,goal).append(tr("needMore",goal-have));
        if (spare>0) row.append(tr("reserve",spare));
        result.add(row);
    }

    static List<Component> checklist(ServerPlayer owner, NumenPlayer her, boolean nether) {
        var me=carried(owner);
        var pal=carried(her);
        var result=new ArrayList<Component>();
        missing(result,"food",me.meals,8,Math.max(0,pal.meals-3));
        missing(result,"pick",me.picks,1,Math.max(0,pal.picks-1));
        missing(result,"blocks",me.blocks,32,pal.blocks);
        missing(result,"torch",me.torches,16,Math.max(0,pal.torches-8));
        if (nether) {
            missing(result,"gold",me.gold,1,0);
            missing(result,"flint",me.ignition,1,pal.ignition);
        }
        if (result.isEmpty()) return List.of(tr(nether?"readyNether":"readyMine"));
        result.add(0,tr("checklist"));
        return result;
    }

    static Component plan(ServerPlayer owner,NumenPlayer her,Attention.Activity what,Daybook book) {
        var tips=new ArrayList<Component>();
        if (owner.getHealth()<=owner.getMaxHealth()*0.35 || her.getHealth()<=her.getMaxHealth()*0.35
                || owner.isOnFire() || her.isOnFire() || owner.isInLava() || her.isInLava()
                || what==Attention.Activity.COMBAT) tips.add(tr("danger"));
        if (book.history.stream().anyMatch(e -> (e.type().equals("risk") || e.type().equals("death"))
                && e.dim().equals(dim(owner)) && e.at().distSqr(owner.blockPosition())<64)) tips.add(tr("nearRisk"));
        int foodHere=food(owner), foodThere=food(her);
        if (foodHere<5 || foodThere<3) tips.add(tr("eat",foodHere,foodThere));
        if (what==Attention.Activity.MINE) {
            int torches=owner.getInventory().countItem(Items.TORCH);
            if (torches<8) tips.add(tr("torchPlan",16-torches,her.getInventory().countItem(Items.TORCH)));
        }
        if (BlockDigger.worn(owner.getMainHandItem()) || BlockDigger.worn(her.getMainHandItem())) tips.add(tr("worn"));
        if (owner.getInventory().getFreeSlot()<0 || her.getInventory().getFreeSlot()<0) tips.add(tr("full"));
        if (owner.level().isNight() || owner.level().isRaining()) tips.add(tr("shelter"));
        if (what==Attention.Activity.BUILD && owner.getMainHandItem().getCount()<=8
                && owner.getMainHandItem().getItem() instanceof BlockItem)
            tips.add(tr("material",owner.getMainHandItem().getHoverName(),owner.getMainHandItem().getCount()));
        if (tips.size()<3) tips.add(tr("tip."+what.name().toLowerCase(Locale.ROOT)));
        if (!book.dream.isEmpty()) tips.add(tr("dream",book.dream));
        return line(tips.subList(0,Math.min(4,tips.size())));
    }

    static Component recap(Daybook book) {
        var lines=new ArrayList<Component>();
        if (!book.dream.isEmpty()) lines.add(tr("dream",book.dream));
        Daybook.Entry progress=null, last=null;
        for (int i=book.history.size()-1;i>=0;i--) {
            var entry=book.history.get(i);
            if (entry.type().equals("goal")) break;
            if (entry.type().equals("progress") && progress==null && !book.dream.isEmpty()) progress=entry;
            if (last==null && Set.of("done","failed","note","learn","diamond").contains(entry.type())) last=entry;
        }
        if (progress!=null) lines.add(tr("lastStep",progress.day(),progress.detail()));
        if (last!=null) lines.add(tr("recent",last.day(),tr("event."+last.type()),last.detail(),at(last.at())));
        return lines.isEmpty()?tr("empty"):line(lines);
    }

    static Component diary(Daybook book,int page) {
        int pages=Math.max(1,(book.history.size()+3)/4);
        if (page<1 || page>pages) throw new IllegalArgumentException();
        var lines=new ArrayList<Component>();
        lines.add(tr("diary",page,pages));
        int start=book.history.size()-1-4*(page-1);
        for (int i=start;i>=0 && i>start-4;i--) {
            var e=book.history.get(i);
            lines.add(tr("entry",e.id(),e.day(),tr("event."+e.type()),
                    e.type().equals("activity")?tr("act."+e.detail()):e.detail(),e.dim(),at(e.at())));
        }
        if (book.history.isEmpty()) lines.add(tr("empty"));
        return line(lines);
    }

    /** Only stand on solid, dry, unoccupied ground. Never plan a bridge or dig a shortcut. */
    static boolean safe(ServerPlayer p,BlockPos at) {
        var l=p.level();
        if (!l.hasChunkAt(at) || !l.getWorldBorder().isWithinBounds(at) || l.isOutsideBuildHeight(at)
                || !l.getBlockState(at).isAir() || !l.getBlockState(at.above()).isAir()
                || !l.getBlockState(at.below()).isFaceSturdy(l,at.below(),net.minecraft.core.Direction.UP)) return false;
        for (var near:BlockPos.betweenClosed(at.offset(-1,-1,-1),at.offset(1,0,1))) {
            if (!l.hasChunkAt(near)) return false;
            var state=l.getBlockState(near);
            if (!state.getFluidState().isEmpty() || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.CAMPFIRE)
                    || state.is(Blocks.SOUL_CAMPFIRE) || state.is(Blocks.CACTUS) || state.is(Blocks.FIRE)
                    || state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.SWEET_BERRY_BUSH)
                    || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.POWDER_SNOW)) return false;
        }
        return true;
    }
}
