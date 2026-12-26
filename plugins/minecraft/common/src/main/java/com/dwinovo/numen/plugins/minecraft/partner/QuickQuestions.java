package com.dwinovo.numen.plugins.minecraft.partner;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 只匹配整句。疑问句不能启动动作。快捷指令的词表是闭集，参数不是玩家编写的脚本。 */
public final class QuickQuestions {
    private QuickQuestions() {}

    private static final Map<String,String> ITEMS = Map.ofEntries(
            Map.entry("火把","torch"), Map.entry("煤","coal"), Map.entry("煤炭","coal"),
            Map.entry("木炭","charcoal"), Map.entry("铁锭","iron_ingot"), Map.entry("铁","iron_ingot"), Map.entry("粗铁","raw_iron"),
            Map.entry("金锭","gold_ingot"), Map.entry("钻石","diamond"), Map.entry("绿宝石","emerald"),
            Map.entry("圆石","cobblestone"), Map.entry("石头","stone"), Map.entry("玻璃","glass"),
            Map.entry("木棍","stick"), Map.entry("橡木板","oak_planks"), Map.entry("橡木原木","oak_log"),
            Map.entry("泥土","dirt"), Map.entry("红石粉","redstone"), Map.entry("小麦","wheat"),
            Map.entry("小麦种子","wheat_seeds"), Map.entry("胡萝卜","carrot"), Map.entry("马铃薯","potato"),
            Map.entry("面包","bread"), Map.entry("熟牛排","cooked_beef"), Map.entry("牛排","cooked_beef"),
            Map.entry("箭","arrow"), Map.entry("末影珍珠","ender_pearl"), Map.entry("黑曜石","obsidian"),
            Map.entry("铁镐","iron_pickaxe"), Map.entry("水桶","water_bucket"), Map.entry("箱子","chest"));
    private static final Pattern END = Pattern.compile("[？?。!！.]+$");
    private static final Pattern COUNT = Pattern.compile(
            "(?:(?:请)?帮我(?:查|看)(?:下|一下)?)?(?:你|我|我们|咱们)(?:身上|背包里|包里)?(?:现在)?(?:还|一共|总共)?有(?:多少|几[个根块份支颗把])([\\p{IsHan}]{1,8})");
    private static final Pattern AFTER = Pattern.compile(
            "([\\p{IsHan}]{1,8}?)(?:还剩多少|还有多少|剩几[个根块份支颗把]|有多少|剩多少)");
    private static final Pattern LOOKUP = Pattern.compile(
            "(?:(?:请)?帮我)?(?:查一下|查下|数一下|查一查|查查)([\\p{IsHan}]{1,8}?)(?:数量|的数量)?");
    private static final Pattern MAKE = Pattern.compile(
            "(?:请)?(?:帮我|给我|麻烦你)?(?:做|制作|合成)(?:一个|一把|一件|一双|一条|一顶|个|把)?"
            + "(一套铁甲|一套铁盔甲|全套铁甲|套铁甲|铁镐|石镐|面包|工作台|箱子|铁头盔|铁胸甲|铁护腿|铁靴子|铁靴)");
    private static final Pattern PLACE = Pattern.compile(
            "(?:记住这里是|标记这里为|把这里标记为|带我去)(家|基地|矿口|矿洞|村庄|农田|仓库|传送门|出生点)");
    private static final Pattern NAMED = Pattern.compile(
            "(开始教学|预览技能|查看备料|标记地点|查询地点) +([\\p{L}\\p{N}_-]{1,24})");
    private static final Pattern ENGLISH = Pattern.compile(
            "how many (torches|diamonds|iron ingots|arrows|emeralds|sticks) do (?:i|we|you) have");

    static String item(String value) {
        String known = ITEMS.get(value);
        return known == null ? null : "minecraft:" + known;
    }

    public static String match(String question) {
        if (question == null || question.length() > 64 || question.isBlank()) return null;
        for (int i=0;i<question.length();i++) if (Character.isISOControl(question.charAt(i))) return null;
        String original=END.matcher(question.strip()).replaceFirst("").strip();
        String q=original.toLowerCase(Locale.ROOT);
        String answer=switch (q) {
            case "下一步做什么","下一步干什么","下一步怎么办","接下来做什么","接下来干什么","我现在该做什么",
                    "我们接下来做什么","我们下一步做什么","我们接下来干嘛","接下来干嘛","现在该干嘛","下一步干嘛",
                    "我该干嘛","现在该做什么","what should we do next","what's next" -> "plan";
            case "你在哪","你在哪儿","你在哪里","你离我多远","我们在哪","我在哪","我在哪儿","我的坐标","你坐标多少",
                    "where are you","where am i" -> "where";
            case "家在哪","家在哪里","家在哪儿","离家多远","我离家多远","我们离家多远","家的坐标","where is home" -> "where 家";
            case "我们去下界还缺什么","去下界还缺什么","去下界要带什么","下界准备好了吗","are we ready for the nether" -> "nether";
            case "出门还缺什么","下矿还缺什么","探险准备好了吗","下矿要带什么","挖矿还缺什么","下矿准备好了吗","are we ready to go mining" -> "adventure";
            case "我们有多少食物","你有多少食物","我有多少食物","还有多少吃的","食物够吗","背包满了吗",
                    "你的背包满了吗","背包还有多少空位","还有多少空位","背包还有几个空位","我们还剩多少食物","how much food do we have" -> "pack";
            case "铁锭够做一套铁甲吗","这些铁够做一套铁甲吗","做一套铁甲还差多少铁锭","铁够做一套铁甲吗",
                    "够做一套铁甲吗","铁够不够做一套盔甲","够不够做一套铁甲","我还差多少铁锭做一套铁甲",
                    "做一套铁甲要多少铁","一套铁甲需要多少铁锭","做一套铁甲还差多少铁","铁够不够做一套铁甲",
                    "do we have enough iron for a full set of armor" -> "armor";
            case "我们上次做了什么","上次做到哪了","上次干到哪了","我们上次做到哪了","我们的目标是什么","what was our goal" -> "recap";
            case "看看共同日记","我们的日记","查看日记","show our diary" -> "diary";
            case "你记住了哪些地方","我们标记了哪些地方","有哪些标记点","show our places" -> "places";
            case "你学会了什么","你学会了哪些技能","你学过什么","what have i taught you" -> "list";
            case "回去的路怎么走","最近的路点在哪","show our route" -> "route";
            default -> count(q);
        };
        if (answer!=null) return answer;
        if (question.indexOf('?')>=0 || question.indexOf('？')>=0) return null;
        return switch(q) {
            case "跟着我","跟我走","跟上我","请跟着我","跟我来","跟随我","follow me" -> "/local follow";
            case "别跟了","别跟着我了","停止跟随","不用跟着我了","stop following me" -> "/local unfollow";
            case "停止当前任务","停止现在的任务","stop current task" -> "/local stop";
            case "刷新库存","刷新仓库清单","refresh stock" -> "/local refresh";
            case "开启默契模式","打开默契模式" -> "/pal helping";
            case "开启观察模式","打开观察模式" -> "/pal watch";
            case "开启陪伴模式","打开陪伴模式" -> "/pal company";
            case "开启自由模式","打开自由模式" -> "/pal free";
            case "停止观察","关闭搭档模式" -> "/pal off";
            case "结束教学","完成教学" -> "/pal finish";
            case "确认制作","确认合成","confirm craft" -> "/pal confirm";
            case "取消制作","取消合成","cancel craft" -> "/pal cancel";
            case "带我回家" -> "/pal lead 家";
            default -> shortcut(original);
        };
    }

    private static String shortcut(String q) {
        var make=MAKE.matcher(q);
        if (make.matches()) return "/pal craft "+switch(make.group(1)) {
            case "套铁甲","一套铁甲","全套铁甲","一套铁盔甲" -> "armor";
            default -> make.group(1);
        };
        var place=PLACE.matcher(q);
        if (place.matches()) return (q.startsWith("带我去")?"/pal lead ":"/pal remember ")+place.group(1);
        var named=NAMED.matcher(q);
        if (!named.matches()) return null;
        return switch(named.group(1)) {
            case "开始教学" -> "/pal teach ";
            case "预览技能" -> "/pal preview ";
            case "查看备料" -> "materials ";
            case "标记地点" -> "/pal remember ";
            case "查询地点" -> "where ";
            default -> throw new IllegalStateException();
        } + named.group(2);
    }

    private static String count(String q) {
        var zh = COUNT.matcher(q);
        if (!zh.matches()) zh = AFTER.matcher(q);
        if (zh.matches()) {
            String id=item(zh.group(1));
            if (id!=null) return "count "+id;
        }
        var lookup=LOOKUP.matcher(q);
        if (lookup.matches()) {
            String id=item(lookup.group(1));
            if (id!=null) return "count "+id;
        }
        var en = ENGLISH.matcher(q);
        if (!en.matches()) return null;
        return "count minecraft:" + switch(en.group(1)) {
            case "torches" -> "torch";
            case "diamonds" -> "diamond";
            case "iron ingots" -> "iron_ingot";
            case "arrows" -> "arrow";
            case "emeralds" -> "emerald";
            case "sticks" -> "stick";
            default -> throw new IllegalStateException();
        };
    }
}
