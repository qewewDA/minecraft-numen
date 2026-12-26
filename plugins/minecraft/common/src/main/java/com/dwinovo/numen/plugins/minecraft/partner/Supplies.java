package com.dwinovo.numen.plugins.minecraft.partner;

import com.dwinovo.numen.api.entity.NumenPlayer;
import com.dwinovo.numen.api.entity.Stacks;
import com.dwinovo.numen.plugins.minecraft.home.OwnerActions;
import com.dwinovo.numen.plugins.minecraft.tools.CraftOps;
import com.dwinovo.numen.script.ApiError;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.*;

import static com.dwinovo.numen.plugins.minecraft.partner.Briefing.*;

/** 即时盘点主背包和快捷栏。未打开的箱子、穿戴和副手都不能算作可交付的原料。 */
final class Supplies {
    private Supplies() {}

    private static final Map<String,Item> SEEDS = Map.of("minecraft:wheat",Items.WHEAT_SEEDS,
            "minecraft:carrots",Items.CARROT,"minecraft:potatoes",Items.POTATO,"minecraft:beetroots",Items.BEETROOT_SEEDS);

    static Item resolve(String id) {
        String alias = QuickQuestions.item(id);
        var key = ResourceLocation.tryParse(alias == null ? id : alias);
        if (key == null) throw new IllegalArgumentException();
        Item item = BuiltInRegistries.ITEM.getOptional(key).orElseThrow(IllegalArgumentException::new);
        if (item == Items.AIR) throw new IllegalArgumentException();
        return item;
    }

    static int count(ServerPlayer p, Item item, boolean plain) {
        int total=0;
        ItemStack sample=new ItemStack(item);
        for (var stack:p.getInventory().items)
            if (stack.is(item) && (!plain || Stacks.sameKind(stack,sample))) total+=stack.getCount();
        return total;
    }

    static int empty(ServerPlayer p) {
        return (int)p.getInventory().items.stream().filter(ItemStack::isEmpty).count();
    }

    static Component pack(ServerPlayer owner,NumenPlayer her) {
        return line(List.of(tr("packOwner",food(owner),empty(owner)),tr("packHer",food(her),empty(her))));
    }

    static Component totals(ServerPlayer owner,NumenPlayer her,String id) {
        Item item=resolve(id);
        int me=count(owner,item,false), pal=count(her,item,false);
        return tr("counts",item.getDescription(),me,pal,me+pal);
    }

    static Component armor(ServerPlayer owner,NumenPlayer her) {
        int need;
        try { need=OwnerActions.armorCost(her); }
        catch (ApiError changed) { return tr("recipeChanged"); }
        int me=count(owner,Items.IRON_INGOT,true), pal=count(her,Items.IRON_INGOT,true);
        int balance=me+pal-need;
        return line(List.of(tr("iron",need,me,pal), tr(balance<0?"short":"left",Math.abs(balance))));
    }

    record Deposit(int keep,int plain) {
        int put() { return keep<0?0:Math.max(0,plain-keep); }
    }
    static Deposit deposit(NumenPlayer her, Daybook.Lesson lesson) {
        var cell=lesson.cells().get(0);
        return new Deposit(OwnerActions.keepAt(her,cell.block(),cell.pos()),count(her,resolve(cell.block()),true));
    }

    static List<Component> materials(NumenPlayer her,Daybook.Lesson lesson) {
        var cell=lesson.cells().get(0);
        if (lesson.type().equals("sort")) {
            Deposit d=deposit(her,lesson);
            return List.of(d.keep()<0?tr("noRule"):tr("sortCost",d.plain(),d.keep(),d.put()));
        }
        if (lesson.type().equals("craft")) {
            try {
                Item output=resolve(cell.block());
                var inputs=OwnerActions.inputs(her,output);
                var plain=her.getInventory().items.stream().filter(s->!s.isEmpty()
                        && Stacks.sameKind(s,new ItemStack(s.getItem()))).toList();
                int ready=CraftOps.feasibleBatch(inputs,Stacks.kinds(plain),1);
                if (ready>0) {
                    OwnerActions.checkMaterials(her,output);
                    return List.of(tr("craftReady",output.getDescription()));
                }
                var needs=new LinkedHashMap<Item,Integer>();
                for (var input:inputs) {
                    var choices=input.getItems();
                    if (choices.length!=1) return List.of(tr("mix",output.getDescription()));
                    needs.merge(choices[0].getItem(),1,Integer::sum);
                }
                return bill(her,needs);
            } catch (ApiError unavailable) { return List.of(tr("checkCraft")); }
        }
        boolean farm=lesson.type().equals("farm");
        var needs=new LinkedHashMap<Item,Integer>();
        for (var entry:lesson.cells()) {
            Item item=farm?SEEDS.get(entry.block()):resolve(entry.block());
            if (item==null) throw new IllegalArgumentException();
            needs.merge(item,1,Integer::sum);
        }
        var rows=new ArrayList<Component>();
        if (farm) rows.add(tr("seedEstimate"));
        rows.addAll(bill(her,needs));
        return rows;
    }

    static List<Component> bill(NumenPlayer her, Map<Item,Integer> needs) {
        var rows=new ArrayList<Component>();
        needs.forEach((item,need)-> {
            int have=count(her,item,true);
            rows.add(tr("supply", item.getDescription(),need,have,Math.max(0,need-have)));
        });
        return rows;
    }
}
