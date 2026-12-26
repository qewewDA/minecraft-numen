package com.dwinovo.numen.plugins.minecraft.partner;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.plugins.minecraft.home.OwnerActions;
import com.dwinovo.numen.plugins.minecraft.tools.CraftOps;
import com.dwinovo.numen.script.ApiError;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

import static com.dwinovo.numen.plugins.minecraft.partner.Briefing.*;

/** One local quote. Contains only immutable data, never world references, a script from chat or permission to repeat. */
record BenchPlan(Product product, String world, UUID owner, UUID worker, BlockPos table, List<String> bills) {
    enum Product {
        ARMOR("铁甲","armor",Items.IRON_HELMET,Items.IRON_CHESTPLATE,Items.IRON_LEGGINGS,Items.IRON_BOOTS),
        HELMET("铁头盔","iron_helmet",Items.IRON_HELMET), CHESTPLATE("铁胸甲","iron_chestplate",Items.IRON_CHESTPLATE),
        LEGGINGS("铁护腿","iron_leggings",Items.IRON_LEGGINGS), BOOTS("铁靴","iron_boots",Items.IRON_BOOTS),
        PICK("铁镐","iron_pickaxe",Items.IRON_PICKAXE), STONE("石镐","stone_pickaxe",Items.STONE_PICKAXE),
        TABLE("工作台","crafting_table",Items.CRAFTING_TABLE), CHEST("箱子","chest",Items.CHEST),
        BREAD("面包","bread",Items.BREAD);

        final String label, id;
        final List<Item> items;
        Product(String label,String id,Item... items) { this.label=label; this.id=id; this.items=List.of(items); }
        Component title() { return this==ARMOR?tr("fullSet"):items.get(0).getDescription(); }
        static Product parse(String value) {
            if ("铁靴子".equals(value)) return BOOTS;
            if ("一套铁甲".equals(value)) return ARMOR;
            for (var p:values()) if (p.label.equals(value) || p.id.equals(value)) return p;
            throw new IllegalArgumentException();
        }
    }

    record Quote(BenchPlan plan,Component text) {
        static Quote reject(String key,Object... args) { return new Quote(null,tr(key,args)); }
    }

    static Quote quote(ServerPlayer owner, NumenPlayer her, Product product) {
        if (her.containerMenu!=her.inventoryMenu || !her.inventoryMenu.getCarried().isEmpty()
                || owner.level()!=her.level() || owner.distanceToSqr(her)>32*32) return Quote.reject("busy");
        var needs=new LinkedHashMap<Item,Integer>();
        var bills=new ArrayList<String>();
        try {
            // The only multi-output plan uses a single verified ingredient across all four recipes.
            if (product==Product.ARMOR) {
                int total=OwnerActions.armorCost(her);
                if (Supplies.count(her,Items.IRON_INGOT,true)<total) {
                    return shortage(owner,her,Map.of(Items.IRON_INGOT,total));
                }
            }
            for (var output:product.items) {
                var inputs=OwnerActions.inputs(her,output);
                OwnerActions.checkMaterials(her,output);
                var picks=CraftOps.previewOne(inputs,her);
                if (picks.isEmpty()) return missing(owner,her,inputs,output);
                for (var pick:picks) needs.merge(pick,1,Integer::sum);
                bills.add(CraftOps.bill(picks));
            }
            if (product==Product.TABLE) {
                var recipe=her.serverLevel().getRecipeManager().byKey(new ResourceLocation(Lessons.id(Items.CRAFTING_TABLE)));
                if (recipe.isEmpty() || !recipe.get().canCraftInDimensions(2,2)) return Quote.reject("recipeChanged");
            }
        } catch (ApiError unavailable) { return Quote.reject("checkCraft"); }
        int slots=product.items.size();
        if (Supplies.empty(her)<slots) return Quote.reject("makeSpace",slots);
        BlockPos bench=product==Product.TABLE?null:nearby(her);
        if (bench==null && product!=Product.TABLE) return Quote.reject("nearTable");
        var lines=new ArrayList<Component>();
        lines.add(tr("craftTitle",product.title(),bench==null?tr("byHand"):at(bench)));
        lines.addAll(Supplies.bill(her,needs));
        lines.add(tr("confirmHint"));
        return new Quote(new BenchPlan(product,dim(her),owner.getUUID(),her.getUUID(),bench,List.copyOf(bills)),line(lines));
    }

    private static Quote missing(ServerPlayer owner,NumenPlayer her,List<Ingredient> inputs,Item output) {
        var needs=new LinkedHashMap<Item,Integer>();
        int planks=0;
        for (var input:inputs) {
            var choices=input.getItems();
            if (choices.length==1) needs.merge(choices[0].getItem(),1,Integer::sum);
            else if (choices.length>0 && Arrays.stream(choices).allMatch(s->s.is(ItemTags.PLANKS))) planks++;
            else return Quote.reject("mix",output.getDescription());
        }
        if (planks==inputs.size()) {
            int have=her.getInventory().items.stream().filter(s->!s.isEmpty() && s.is(ItemTags.PLANKS)
                    && Stacks.sameKind(s,new ItemStack(s.getItem())) && inputs.get(0).test(s)).mapToInt(ItemStack::getCount).sum();
            if (have<planks) return Quote.reject("needBoards",planks,have,planks-have);
        }
        return planks==0?shortage(owner,her,needs):Quote.reject("mix",output.getDescription());
    }

    private static Quote shortage(ServerPlayer owner,NumenPlayer her,Map<Item,Integer> needs) {
        var rows=new ArrayList<Component>();
        rows.add(tr("giveFirst"));
        rows.addAll(Supplies.bill(her,needs));
        needs.forEach((item,n)->{
            int give=Math.min(Supplies.count(owner,item,true),n-Supplies.count(her,item,true));
            if (give>0) rows.add(tr("canGive",item.getDescription(),give));
        });
        return new Quote(null,line(rows));
    }

    /** Only inspect the small, already loaded volume around the companion, never a remote worksite. */
    private static BlockPos nearby(NumenPlayer her) {
        var level=her.level();
        var here=her.blockPosition();
        var eye=her.getEyePosition();
        BlockPos best=null;
        double dist=3.5*3.5;
        for (var pos:BlockPos.betweenClosed(here.offset(-3,-2,-3),here.offset(3,4,3))) {
            double d=pos.distToCenterSqr(eye);
            if (d>dist || level.isOutsideBuildHeight(pos) || !level.hasChunkAt(pos)
                    || !level.getBlockState(pos).is(Blocks.CRAFTING_TABLE) || !level.getWorldBorder().isWithinBounds(pos)
                    || !level.hasChunkAt(new BlockPos(pos.getX(),here.getY(),here.getZ()))
                    || !level.hasChunkAt(new BlockPos(here.getX(),here.getY(),pos.getZ()))) continue;
            var hit=level.clip(new ClipContext(eye,Vec3.atCenterOf(pos),ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,her));
            if (hit.getType()!=HitResult.Type.BLOCK || !hit.getBlockPos().equals(pos)) continue;
            best=pos.immutable(); dist=d;
        }
        return best;
    }

    String script() {
        var code=new StringBuilder("local n=0; ");
        if (table!=null) code.append("local pos=").append(Lessons.xyz(table)).append("; ");
        for (int i=0;i<product.items.size();i++) {
            if (table!=null) code.append("local b=minecraft.block(pos); if not b.in_reach or b.name~='minecraft:crafting_table' ")
                    .append("or not minecraft.sight(pos).visible then return n end; ");
            // Item IDs come only from the live registry. The bill includes one ID per occupied recipe cell.
            code.append("local ok,r=pcall(minecraft.craft,'").append(Lessons.id(product.items.get(i)))
                    .append("',{bill='").append(bills.get(i)).append("'").append(table==null?"":",at=pos")
                    .append("}); if not ok or r.crafted~=1 then return n end; n=n+1; ");
        }
        return code.append("return n").toString();
    }
}
