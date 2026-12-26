package com.dwinovo.numen.plugins.minecraft.partner;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.plugins.minecraft.partner.Daybook.Cell;
import com.dwinovo.numen.plugins.minecraft.partner.Daybook.Lesson;

import java.util.*;

/** A demonstration is a bounded pattern of observed cells or one known recipe. Never store executable text. */
final class Lessons {
    static final Set<String> CROPS = Set.of("minecraft:wheat","minecraft:carrots","minecraft:potatoes","minecraft:beetroots");
    static final Set<String> BLOCKS = Set.of("minecraft:cobblestone","minecraft:stone","minecraft:stone_bricks",
            "minecraft:dirt","minecraft:bricks","minecraft:glass","minecraft:oak_planks","minecraft:spruce_planks",
            "minecraft:birch_planks","minecraft:deepslate","minecraft:cobbled_deepslate","minecraft:smooth_stone");
    static final List<Item> RECIPES = List.of(Items.BREAD,Items.STONE_PICKAXE,Items.IRON_PICKAXE,Items.IRON_HELMET,
            Items.IRON_CHESTPLATE,Items.IRON_LEGGINGS,Items.IRON_BOOTS,Items.CHEST,Items.CRAFTING_TABLE);
    final String name, dim;
    final long until;
    private final List<Cell> cells = new ArrayList<>();
    private final Map<Item,Integer> crafted = new HashMap<>();
    private final Map<Item,Integer> inventory = new HashMap<>();
    private final Map<BlockPos,Map<Item,Integer>> stores = new LinkedHashMap<>();
    private String type;
    private boolean invalid;

    Lessons(ServerPlayer owner,String name) {
        this.name=name;
        dim=dimension(owner);
        until=owner.level().getGameTime()+2400;
        for (var item:RECIPES) crafted.put(item,owner.getStats().getValue(Stats.ITEM_CRAFTED.get(item)));
        for (var stack:owner.getInventory().items) {
            if (!stack.isEmpty() && !stack.hasTag()) inventory.merge(stack.getItem(),stack.getCount(),Integer::sum);
        }
    }

    static String dimension(ServerPlayer player) { return player.level().dimension().location().toString(); }
    static String block(BlockState s) {return BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();}
    static String id(Item item) {return BuiltInRegistries.ITEM.getKey(item).toString();}

    void sample(ServerPlayer owner,Witness.Change change) {
        if (!dim.equals(change.dimension()) || invalid) return;
        if (change.event()==GameEvent.CONTAINER_OPEN && stores.size()<4 && !stores.containsKey(change.pos())) {
            var counts=box(owner,change.pos());
            if (counts!=null) stores.put(change.pos(),counts);
        }
        if (change.state()==null) return;
        var kind=block(change.state());
        if ((change.event()==GameEvent.BLOCK_PLACE || change.event()==GameEvent.BLOCK_DESTROY) && CROPS.contains(kind))
            add("farm",new Cell(change.pos(),kind));
        else if (change.event()==GameEvent.BLOCK_PLACE && BLOCKS.contains(kind))
            add("build",new Cell(change.pos(),kind));
    }

    private static Map<Item,Integer> box(ServerPlayer owner,BlockPos pos) {
        if (!owner.level().hasChunkAt(pos) || !owner.level().getBlockState(pos).is(Blocks.BARREL)
                || !(owner.level().getBlockEntity(pos) instanceof Container c)) return null;
        Map<Item,Integer> counts=new HashMap<>();
        for (int i=0;i<c.getContainerSize();i++) {
            var s=c.getItem(i);
            if (!s.isEmpty() && !s.hasTag()) counts.merge(s.getItem(),s.getCount(),Integer::sum);
        }
        return counts;
    }

    private void add(String kind,Cell cell) {
        if (cells.contains(cell)) return;
        if (cells.size()>=16 || (type!=null && !kind.equals(type))) { invalid=true; return; }
        type=kind; cells.add(cell);
    }

    Lesson finish(ServerPlayer owner) {
        if (!dim.equals(dimension(owner)) || owner.level().getGameTime()>until) throw new IllegalArgumentException();
        for (var e:crafted.entrySet()) if (owner.getStats().getValue(Stats.ITEM_CRAFTED.get(e.getKey()))>e.getValue())
            add("craft",new Cell(owner.blockPosition(),id(e.getKey())));
        for (var e:stores.entrySet()) {
            var box=box(owner,e.getKey());
            if (box==null) continue;
            for (var before:inventory.entrySet()) {
                Item item=before.getKey();
                int moved=before.getValue()-owner.getInventory().countItem(item);
                if (moved>0 && box.getOrDefault(item,0)-e.getValue().getOrDefault(item,0)==moved)
                    add("sort",new Cell(e.getKey(),id(item)));
            }
        }
        if (invalid || type==null || (type.equals("craft") || type.equals("sort")) && cells.size()!=1)
            throw new IllegalArgumentException();
        if (type.equals("build")) for (var cell:cells)
            if (!owner.level().hasChunkAt(cell.pos()) || !block(owner.level().getBlockState(cell.pos())).equals(cell.block()))
                throw new IllegalArgumentException();
        return new Lesson(type,dim,cells);
    }

    static String xyz(BlockPos p) { return "{x="+p.getX()+",y="+p.getY()+",z="+p.getZ()+"}"; }

    static List<Cell> translated(Lesson lesson,BlockPos anchor) {
        if (anchor==null) return lesson.cells();
        if (!lesson.type().equals("build") && !lesson.type().equals("farm")) throw new IllegalArgumentException();
        BlockPos first=lesson.cells().get(0).pos();
        return lesson.cells().stream().map(c->new Cell(anchor.offset(c.pos().subtract(first)),c.block())).toList();
    }

    static String script(Lesson lesson,BlockPos anchor,NumenPlayer her,ServerPlayer owner) {
        return script(lesson,anchor,her,owner,null);
    }

    static String script(Lesson lesson,BlockPos anchor,NumenPlayer her,ServerPlayer owner,Supplies.Deposit expected) {
        if (!lesson.dim().equals(dimension(her)) || !lesson.dim().matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException();
        var cells=translated(lesson,lesson.type().equals("craft") ? null : anchor);
        if (lesson.type().equals("craft")) {
            String item=cells.get(0).block();
            if (RECIPES.stream().noneMatch(i->id(i).equals(item)) || anchor==null
                    || !near(her,owner,anchor) || !her.level().getBlockState(anchor).is(Blocks.CRAFTING_TABLE))
                throw new IllegalArgumentException();
            return "minecraft.craft('"+item+"',{at="+xyz(anchor)+"}); return 1";
        }
        var out=new StringJoiner(",","{","}");
        for (var c:cells) {
            if (!near(her,owner,c.pos())) throw new IllegalArgumentException();
            String item=c.block();
            if (lesson.type().equals("sort")) {
                if (anchor!=null || !her.level().getBlockState(c.pos()).is(Blocks.BARREL)) throw new IllegalArgumentException();
                return "for _,r in ipairs(minecraft.stock_rules()) do if r.item=='"+item+"' and r.pos.x=="+c.pos().getX()
                    +" and r.pos.y=="+c.pos().getY()+" and r.pos.z=="+c.pos().getZ()
                    +" then for _,s in ipairs(minecraft.items()) do if s.item==r.item and s.kind==r.plain_kind and s.count>r.keep "
                    +(expected==null?"":"and r.keep=="+expected.keep()+" and s.count=="+expected.plain()+" ")
                    +"then local b=minecraft.balance_stock(r.item); return b.put end end end end return 0";
            }
            if (lesson.type().equals("farm")) {
                if (!CROPS.contains(item) || !her.level().getBlockState(c.pos().below()).is(Blocks.FARMLAND))
                    throw new IllegalArgumentException();
            } else if (!BLOCKS.contains(item) || !her.level().getBlockState(c.pos()).isAir()
                    || her.blockPosition().equals(c.pos()) || owner.blockPosition().equals(c.pos())) throw new IllegalArgumentException();
            out.add("{name='"+item+"',pos="+xyz(c.pos())+"}");
        }
        if (lesson.type().equals("farm"))
            return "local r=minecraft.idle_chores('"+lesson.dim()+"',{cells="+out+",plant=true}); return r.harvested+r.planted";
        var job="'demo-"+UUID.randomUUID().toString().substring(0,12)+"'";
        return "local n="+job+"; minecraft.plan_build(n,"+out+"); local ok,r=pcall(minecraft.run_project,n,16); "
            +"minecraft.forget_project(n); if not ok then error(r,0) end "
            +"if r.project.finished then return r.project.completed end return 0";
    }

    static String light(BlockPos pos) {
        return """
            local pos=%s
            local cell=minecraft.block(pos)
            if not cell.in_reach or not cell.is_air then return 0 end
            for _,s in ipairs(minecraft.items()) do
              if s.item=="minecraft:torch" and s.kind==minecraft.plain_kind(s.item) and s.count>0 then
                minecraft.use_block(pos,{item=s,sneak=true})
                if minecraft.block(pos).name=="minecraft:torch" then return 1 end
                return 0
              end
            end
            return 0
            """.formatted(xyz(pos));
    }

    static boolean near(NumenPlayer her,ServerPlayer owner,BlockPos at) {
        var level=her.level();
        return !level.isOutsideBuildHeight(at) && level.getWorldBorder().isWithinBounds(at)
            && her.blockPosition().distSqr(at)<=24*24 && owner.blockPosition().distSqr(at)<=32*32 && level.hasChunkAt(at);
    }
}
