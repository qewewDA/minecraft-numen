package com.dwinovo.numen.script;

import com.dwinovo.numen.script.lua.LuaEngine;
import com.google.gson.JsonElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuaEngineHardeningTest {

    private static List<Object> binaryDag(int levels) {
        List<Object> node = List.of();
        for (int i = 0; i < levels; i++) {
            List<Object> parent = new ArrayList<>(2);
            parent.add(node);
            parent.add(node);
            node = parent;
        }
        return node;
    }

    private static List<Object> deepList(int levels) {
        List<Object> cur = List.of();
        for (int i = 0; i < levels; i++) {
            List<Object> parent = new ArrayList<>(1);
            parent.add(cur);
            cur = parent;
        }
        return cur;
    }

    @Test
    @Timeout(5)
    void luaDisplayRejectsBinaryDagBomb() {
        LuaEngine engine = new LuaEngine();
        List<Object> dag = binaryDag(30);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> engine.display(dag));
        assertTrue(err.getMessage().contains("node limit"), err.getMessage());
    }

    @Test
    void luaDisplayAllowsSharedSmallContainers() {
        LuaEngine engine = new LuaEngine();
        Map<String, Object> shared = Map.of("x", 1);
        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("a", shared);
        outer.put("b", shared);

        assertEquals("{\"a\":{\"x\":1},\"b\":{\"x\":1}}", engine.display(outer));
    }

    @Test
    void luaDisplayRejectsCyclicContainers() {
        LuaEngine engine = new LuaEngine();
        Map<String, Object> cyclicMap = new LinkedHashMap<>();
        cyclicMap.put("self", cyclicMap);
        IllegalArgumentException mapErr = assertThrows(IllegalArgumentException.class, () -> engine.display(cyclicMap));
        assertTrue(mapErr.getMessage().contains("cyclic"), mapErr.getMessage());

        List<Object> cyclicList = new ArrayList<>();
        cyclicList.add(cyclicList);
        IllegalArgumentException listErr = assertThrows(IllegalArgumentException.class, () -> engine.display(cyclicList));
        assertTrue(listErr.getMessage().contains("cyclic"), listErr.getMessage());
    }

    @Test
    void luaDisplayRejectsDeepNesting() {
        LuaEngine engine = new LuaEngine();
        List<Object> deep = deepList(70);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> engine.display(deep));
        assertTrue(err.getMessage().contains("deep"), err.getMessage());
    }

    @Test
    @Timeout(5)
    void jsonValuesRejectsBinaryDagBomb() {
        List<Object> dag = binaryDag(30);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> JsonValues.toJson(dag));
        assertTrue(err.getMessage().contains("node limit"), err.getMessage());
    }

    @Test
    void jsonValuesAllowsSharedSmallContainers() {
        Map<String, Object> shared = Map.of("x", 1);
        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("a", shared);
        outer.put("b", shared);

        JsonElement json = JsonValues.toJson(outer);
        assertEquals("{\"a\":{\"x\":1},\"b\":{\"x\":1}}", json.toString());
    }

    @Test
    void jsonValuesRejectsCyclicContainersAndFoldedCycle() {
        Map<String, Object> cyclicMap = new LinkedHashMap<>();
        cyclicMap.put("self", cyclicMap);
        IllegalArgumentException mapErr = assertThrows(IllegalArgumentException.class, () -> JsonValues.toJson(cyclicMap));
        assertTrue(mapErr.getMessage().contains("cyclic"), mapErr.getMessage());

        List<Object> cyclicList = new ArrayList<>();
        cyclicList.add(cyclicList);
        IllegalArgumentException listErr = assertThrows(IllegalArgumentException.class, () -> JsonValues.toJson(cyclicList));
        assertTrue(listErr.getMessage().contains("cyclic"), listErr.getMessage());

        Map<String, Object> shown = new LinkedHashMap<>();
        Map<String, Object> hidden = new LinkedHashMap<>();
        JsonValues.Folded folded = new JsonValues.Folded(shown, hidden);
        hidden.put("loop", folded);
        IllegalArgumentException foldedErr = assertThrows(IllegalArgumentException.class, () -> JsonValues.toJson(folded));
        assertTrue(foldedErr.getMessage().contains("cyclic"), foldedErr.getMessage());
    }

    @Test
    void jsonValuesRejectsDeepNesting() {
        List<Object> deep = deepList(70);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> JsonValues.toJson(deep));
        assertTrue(err.getMessage().contains("deep"), err.getMessage());
    }

    @Test
    @Timeout(5)
    void luaEngineRunAnswerReturnsImmediatelyAfterClose() throws Exception {
        ScriptRun run = newLuaEngineRun();
        Object answer = newAnswer("ok", null);
        Method answerMethod = run.getClass().getDeclaredMethod("answer", answer.getClass());
        answerMethod.setAccessible(true);

        run.close();
        Object step = answerMethod.invoke(run, answer);

        assertInstanceOf(ScriptRun.Done.class, step);
    }

    @Test
    @Timeout(5)
    void luaEngineRunAnswerUnblocksWhenClosedConcurrently() throws Exception {
        ScriptRun run = newLuaEngineRun();
        Object answer = newAnswer("ok", null);
        Method answerMethod = run.getClass().getDeclaredMethod("answer", answer.getClass());
        answerMethod.setAccessible(true);

        AtomicReference<Object> stepRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                stepRef.set(answerMethod.invoke(run, answer));
            } catch (Throwable t) {
                errorRef.set(t);
            }
        }, "test-lua-answer-caller");
        caller.setDaemon(true);
        caller.start();

        Thread.sleep(30L);
        assertTrue(caller.isAlive(), "answer should wait while run is still open");

        run.close();
        caller.join(2_000L);

        assertFalse(caller.isAlive(), "answer hung after run.close()");
        assertNull(errorRef.get());
        assertInstanceOf(ScriptRun.Done.class, stepRef.get());
    }

    private static ScriptRun newLuaEngineRun() throws Exception {
        LuaEngine engine = new LuaEngine();
        Class<?> runClass = Class.forName("com.dwinovo.numen.script.lua.LuaEngine$Run");
        Constructor<?> ctor = runClass.getDeclaredConstructor(
                LuaEngine.class, String.class, String.class, ScriptCatalog.class, Consumer.class);
        ctor.setAccessible(true);
        Consumer<String> printer = s -> { };
        return (ScriptRun) ctor.newInstance(engine, "test", "", null, printer);
    }

    private static Object newAnswer(Object value, Map<String, Object> raise) throws Exception {
        Class<?> answerClass = Class.forName("com.dwinovo.numen.script.lua.LuaEngine$Answer");
        Constructor<?> ctor = answerClass.getDeclaredConstructor(Object.class, Map.class);
        ctor.setAccessible(true);
        return ctor.newInstance(value, raise);
    }
}
