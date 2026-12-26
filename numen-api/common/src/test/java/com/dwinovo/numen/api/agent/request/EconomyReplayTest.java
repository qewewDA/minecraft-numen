package com.dwinovo.numen.api.agent.request;

import com.dwinovo.numen.api.agent.llm.ConvoState.Msg;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.llm.NumenLlmClient;
import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.memory.MemoryShelf;
import com.dwinovo.numen.api.agent.memory.NoteBook;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.tool.ApiSearchTool;
import com.dwinovo.numen.api.agent.tool.ScriptTool;
import com.dwinovo.numen.api.seat.Catalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 可在两个版本的同一源码集下运行。只经过实际请求预估器，不启动网络或读取个人会话。 */
class EconomyReplayTest {
    private final ApiSearchTool api = new ApiSearchTool();
    private final ScriptTool lua = new ScriptTool();
    private final String prompt = SystemPromptComposer.compose(null,
            new Catalog("", List.of("minecraft", "numen"), List.of()), "");
    private final List<Msg> rows = new ArrayList<>();
    private final LlmEndpoint endpoint = LlmEndpoint.unresolved("");

    private int input() {
        return NumenLlmClient.estimateInput(endpoint, rows, List.of(api,lua), prompt);
    }

    private void call(String tool, String arguments, String text) {
        String id = "r" + rows.size();
        rows.add(new Msg.Assistant(new AssistantTurn("",List.of(new LlmToolCall(id,tool,arguments)),null)));
        rows.add(new Msg.Tool(id, ToolOutcome.success(text)));
    }

    private void log(String scenario, long total, int turns) {
        assertTrue(total > 0);
        System.out.printf("NUMEN_INPUT %s %d %d %d%n",scenario,turns,total,input());
    }

    @Test void replay() {
        rows.add(new Msg.User("<query>你觉得今天我们先做什么？</query>"));
        log("chat", input(), 1);
        String items = IntStream.range(0, 22).mapToObj(i -> "{\"item\":\"minecraft:sample_" + i
                + "\",\"count\":" + (i+1) + "}").collect(Collectors.joining(",", "[", "]"));
        long cost = 0;
        for (int i=0; i<7; i++) {
            call(lua.name(), "{\"code\":\"return minecraft.items()\"}", "ok · 1 call · 0 s\nreturned: " + items);
            cost += input();
        }
        log("same-inventory", cost, 7);
        rows.clear();
        rows.add(new Msg.User("<query>还剩多少材料？</query>"));
        cost=0;
        for (int i=0; i<7; i++) {
            call(lua.name(), "{\"code\":\"return minecraft.items()\"}", "ok · 1 call · " + i + " s\nreturned: " + items);
            cost += input();
        }
        log("different-duration", cost, 7);
        rows.clear();
        rows.add(new Msg.User("<query>帮我查一下这些物品，用前面的材料做一个工作台。</query>"));
        cost=0;
        for (int i=0; i<7; i++) {
            call(lua.name(), "{\"code\":\"return minecraft.items()\"}", "ok · 1 call · 0 s\nreturned: "
                    + items.replace("sample_0","block_"+i));
            cost += input();
        }
        log("changed-inventory", cost, 7);
        rows.clear();
        rows.add(new Msg.User("<query>帮我看一下仓库，然后回来。</query>"));
        String docs=IntStream.range(1,51).mapToObj(i->"--- Read the state of fixture "+i
                +".\nfunction minecraft.sample_"+i+"(pos) end").collect(Collectors.joining("\n"));
        cost=0;
        for(int i=0; i<4; i++) {
            call(api.name(), "{\"query\":\"select:minecraft\"}",docs);
            cost+=input();
            call(lua.name(), "{\"code\":\"return minecraft.items()\"}", "ok · 1 call · 0 s\nreturned: "+i);
            cost+=input();
        }
        log("repeat-documents",cost,8);
        rows.clear();
        var notes=new NoteBook(new MemoryShelf(),()->7);
        var memory=new MemoryPreamble(notes);
        for(int i=0; i<40; i++) notes.write("north-"+i,"北山矿道休息站 "+i+" 号，备有火把，石镐和面包","world","站点");
        cost=0;
        for (int i=0; i<8; i++) {
            notes.write("north-2","北山二号站已补给第 "+(i+1)+" 次","world","现场核实");
            rows.add(new Msg.User(memory.next()+"\n<query>记下站点变化</query>"));
            cost+=input();
            rows.add(new Msg.Assistant(new AssistantTurn("记好了。",List.of(),null)));
        }
        rows.remove(rows.size()-1);
        log("one-note-changed",cost,8);
    }
}
