package com.dwinovo.numen.plugins.minecraft.partner;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class QuickQuestionsTest {
    private static final Map<String,String> LOCAL = Map.ofEntries(
            Map.entry(" 我还有多少铁锭？  ","count minecraft:iron_ingot"),
            Map.entry("你包里有几根火把","count minecraft:torch"),
            Map.entry("铁锭还有多少？","count minecraft:iron_ingot"),
            Map.entry("查一下橡木原木的数量","count minecraft:oak_log"),
            Map.entry("帮我查一下我们有多少粗铁","count minecraft:raw_iron"),
            Map.entry("我们有多少铁","count minecraft:iron_ingot"),
            Map.entry("我有几颗钻石","count minecraft:diamond"),
            Map.entry("How many torches do I have?","count minecraft:torch"),
            Map.entry("下一步怎么办？","plan"),
            Map.entry("食物够吗","pack"),
            Map.entry("铁够不够做一套盔甲？","armor"),
            Map.entry("上次做到哪了","recap"),
            Map.entry("你在哪","where"),
            Map.entry("家在哪儿？","where 家"),
            Map.entry("查询地点 北门A","where 北门A"),
            Map.entry("我们去下界还缺什么？","nether"),
            Map.entry("下矿准备好了吗","adventure"),
            Map.entry("你学过什么","list"),
            Map.entry("查看日记","diary"),
            Map.entry("跟我走！","/local follow"),
            Map.entry("别跟了","/local unfollow"),
            Map.entry("刷新库存","/local refresh"),
            Map.entry("记住这里是家","/pal remember 家"),
            Map.entry("带我回家","/pal lead 家"),
            Map.entry("开始教学 小麦田01","/pal teach 小麦田01"),
            Map.entry("查看备料 大门A","materials 大门A"),
            Map.entry("帮我做一套铁甲","/pal craft armor"),
            Map.entry("做个工作台","/pal craft 工作台"),
            Map.entry("帮我合成一把铁镐","/pal craft 铁镐"),
            Map.entry("确认制作","/pal confirm"),
            Map.entry("取消合成","/pal cancel"));
    private static final List<String> CHAT=List.of(
            "", "  ","帮我看看这是什么","我有多少铁锭，够用就做把铁镐","如果我说跟着我会怎样","他叫你跟我走",
            "跟着我？","跟我走！？","可以跟我走吗","不要跟我走","'跟我走'","“跟我走”","跟我走\n捡东西",
            "跟着我然后帮我打怪","你能做个工作台吗","做一套铁甲？","别做铁甲","好","好的","确定","确认制作？",
            "我有多少秘密","我们有多少箱子的物资","我有多少minecraft:stone","我们有多少钻石？你能帮我找一些吗",
            "家在哪，我想搬家","标记地点 家/删日记","标记地点 X 删日记","带我去 家之后挖矿","教我怎么打末影龙",
            "带我去家然后整理仓库","我有多少火把\n","跟我来\0","/pal 执行 水果","开启自动采矿",
            "帮我做一套铁甲给自己穿","给我取出所有钻石","/local stop","这".repeat(65),"确认制作\u200b");

    @Test void exactShortcuts() {
        LOCAL.forEach((text,target)->assertEquals(target,QuickQuestions.match(text),text));
    }
    @Test void ambiguousAndCompoundMessagesStayInChat() {
        assertNull(QuickQuestions.match(null));
        CHAT.forEach(text->assertNull(QuickQuestions.match(text),text));
        LOCAL.forEach((text,target)->{
            if (target.startsWith("/")) {
                for (String extra:List.of("？","?","，接着去挖矿",";return 1","\n"))
                    assertNull(QuickQuestions.match(text+extra),text+extra);
                assertNull(QuickQuestions.match("不要"+text),text);
            }
        });
    }
    @Test void replayWithoutCallingAnyModel() {
        var examples=new java.util.ArrayList<>(LOCAL.keySet());
        examples.addAll(CHAT);
        for (int i=0;i<100;i++) for (var text:examples) QuickQuestions.match(text);
        int hits=0, rounds=400;
        long start=System.nanoTime();
        for (int i=0;i<rounds;i++) for (var text:examples) if (QuickQuestions.match(text)!=null) hits++;
        long ns=System.nanoTime()-start;
        assertEquals(LOCAL.size()*rounds,hits);
        System.out.printf("NUMEN_LOCAL %d %d %d %d%n",LOCAL.size(),CHAT.size(),examples.size()*rounds,ns);
    }
}
