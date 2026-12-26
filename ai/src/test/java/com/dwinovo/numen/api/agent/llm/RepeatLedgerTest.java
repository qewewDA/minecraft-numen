package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.llm.ConvoState.Msg;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.IToolSpec;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RepeatLedgerTest {
    private final LlmEndpoint ep = LlmEndpoint.unresolved("");
    private final List<Msg> rows = new ArrayList<>();
    private final IToolSpec docs = new IToolSpec() {
        public String name() { return "reference"; }
        public String description() { return "test"; }
        public Map<String,Object> parameterSchema() { return Map.of(); }
        public boolean referenceLookup() { return true; }
        public boolean keepFullResult() { return true; }
    };

    private void add(String name, String args, String receipt) {
        String id="r"+rows.size();
        rows.add(new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall(id,name,args)),null)));
        rows.add(new Msg.Tool(id,receipt));
    }

    private static String data(List<Msg> wire, int n) {
        return ToolOutcome.modelText(((Msg.Tool)wire.get(2*n+1)).content());
    }

    @Test void sixSuccessesUseOneAnchorAndKeepActualTimings() {
        String content = "\nreturned: " + "stock ".repeat(80);
        for (int i=0; i<6; i++) add("Lua","{}",ToolOutcome.success("ok · 1 call · "+i+" s"+content));
        var cache=new ToolOutcome.Cache();
        var wire=HistoryProjection.apply(rows,ep,List.of(),cache);
        assertTrue(data(wire,0).endsWith(content));
        for (int i=1; i<6; i++) {
            assertTrue(data(wire,i).startsWith("ok · 1 call · "+i+" s\n"));
            assertTrue(data(wire,i).contains("identical"));
            assertTrue(data(rows,i).endsWith(content));
            assertSame(rows.get(i*2),wire.get(i*2));
        }
        CompactSplit.estimateTokens(wire,ep,cache);
        assertEquals(wire,HistoryProjection.apply(rows,ep,List.of()));
    }

    @Test void doNotFoldDifferentCountsPartialOutputsOrNewData() {
        String first="ok · 1 call · 0 s\nreturned: "+"x".repeat(400);
        add("Lua","{}",ToolOutcome.success(first));
        add("Lua","{}",ToolOutcome.success(first.replace("1 call","2 calls")));
        add("Lua","{}",ToolOutcome.success(first+"changed"));
        add("Lua","{}",ToolOutcome.failure(first+"changed"));
        add("Lua","{}",ToolOutcome.success(first+"\nstderr:\nmodified"));
        add("Lua","{}",ToolOutcome.success(first+"\nstderr:\nmodified"));
        assertSame(rows,HistoryProjection.apply(rows,ep,List.of()));
        rows.clear();
        for (int i=0;i<4;i++) add("Lua","{}",ToolOutcome.success(first+"z".repeat(9000)));
        var wire=HistoryProjection.apply(rows,ep,List.of());
        for (int i=0;i<4;i++) assertTrue(data(wire,i).contains("shortened"));
    }

    @Test void referenceOnlyLinksAnExactSuccessfulDocumentInThisProjection() {
        String body="reference material ".repeat(500);
        String content=ToolOutcome.success(body);
        add("reference","{}",content);
        add("Lua","{}",ToolOutcome.success("Hello"));
        add("reference","{}",content);
        add("reference","{\"q\":2}",content);
        add("reference","{}",ToolOutcome.success(body+"changed"));
        add("reference","{}",ToolOutcome.failure(body));
        add("reference","{}",ToolOutcome.failure(body));
        var wire=HistoryProjection.apply(rows,ep,List.of(docs));
        assertEquals(body,data(wire,0));
        assertTrue(data(wire,2).contains("Identical documentation"));
        assertEquals(body,data(wire,3));
        assertEquals(body+"changed",data(wire,4));
        assertSame(rows.get(13),wire.get(13));
        var fresh=HistoryProjection.apply(rows.subList(4,rows.size()),ep,List.of(docs));
        assertEquals(body,data(fresh,0));
        assertEquals(content, ((Msg.Tool)rows.get(5)).content());
    }

    @Test void retainReturnedQuantityAfterVerboseActionLog() {
        String message="ok · 8 calls · 12 s\nstderr:\n"+"dug stone\n".repeat(230)+"\nreturned: {\"put\":8}\nstdout:\n";
        String text=ToolOutcome.modelText(ToolOutcome.shorten(ToolOutcome.success(message),300));
        assertEquals(300,text.length());
        assertTrue(text.startsWith("ok · 8 calls · 12 s"));
        assertTrue(text.contains("shortened"));
        assertTrue(text.endsWith("returned: {\"put\":8}"));
    }
}
