package com.dwinovo.numen.api.agent.tool;

import com.dwinovo.numen.script.ScriptEngine;
import com.dwinovo.numen.script.ScriptLimits;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Map;

/**
 * 她在世界里做事的工具:一段程序(语言见 {@link ScriptEngine},眼下是 Lua),一次调用跑完,回一张回执。程序里的每个 API 函数
 * ({@code plugin.work.dig(b)})是登记处的一个函数,读法与执行见 {@code com.dwinovo.numen.api.sdk.Dispatcher};模块里的函数
 * ({@code plugin.move.walk})用同一种语言写成,程序按名字直接用。工具名与程序怎么写随脚本语言,其余都与语言无关。
 *
 * <p>程序由大脑的派发器跑({@code SerialCalls} 认出这个工具,经 {@code ScriptCall} 逐个派调用、等身体收尾、在调用之间停下),
 * 不经 {@link #invoke}。外接大脑经 {@code LoopHands} 跑它,交给的是同伴自己的那一个派发器(内置循环闲着时借用)。
 */
public final class ScriptTool implements NumenTool {

    /** 参数里程序的那个键。 */
    private static final String CODE = "code";
    /** 参数里这段程序做什么的那一句:主人在面板上读到的。 */
    private static final String DESCRIPTION = "description";
    /** 参数里这段程序放不放后台(名字照 Claude Code)。 */
    private static final String RUN_IN_BACKGROUND = "run_in_background";

    /**
     * 一次调用写下的东西。
     *
     * @param code        程序
     * @param description 这段程序做什么,一句话,用她和主人说话的语言写
     * @param runInBackground 放在后台跑:服务端受理了这次调用就结算,回执之后作为一条事件到
     */
    public record Program(String code, String description, boolean runInBackground) {}

    @Override
    public String name() {
        return ScriptEngine.IN_USE.toolName();
    }

    @Override
    public String description() {
        // 照 Claude Code 的工具描述写:动词起头,只说它做什么、环境是什么样;对所有插件一样,不点名任何一个的函数
        ScriptEngine engine = ScriptEngine.IN_USE;
        return "Runs a " + engine.language() + " program through your API. " + engine.howToCall() + "\n"
                + "- Read missing guides and signatures with " + ScriptEngine.DOCS_TOOL
                + ". Reuse visible docs. Never guess arguments. Combine dependent steps into one bounded program. "
                + "Return only needed fields, totals and blockers. Check progress and stop on failure or danger.\n"
                + "- Receipt: outcome, call count and time or failing line and hint. stderr lists actions, changes and "
                + "errors (even caught ones). Then returned value and stdout. Tables use JSON. Output over "
                + ScriptLimits.RETURNED_CHARS + " characters is marked as cut.\n"
                + "- A body job checks feasibility first. Failure to start leaves current work intact. The program "
                + "waits for each job except standing ones like following. A timeout reports progress for resuming.\n"
                + "- Limits: " + ScriptLimits.COMMANDS + " API calls, " + ScriptLimits.WALL_MILLIS / 60_000
                + " minutes, " + ScriptLimits.INSTRUCTIONS_PER_SLICE + " instructions between calls.\n"
                + "- Wait by default. For long work set " + RUN_IN_BACKGROUND + "=true. Urgent input can also move "
                + "work to the background. You get its id now and a program_ended event later. Never poll or set a timer.\n"
                + "- Programs run side by side. One body job at a time. A new job replaces the old (interrupted error "
                + "unless caught with pcall). Quick actions return control. numen.stop({id = \"<program id>\"}) "
                + "stops the program and its pending job. Find the id in <running_program> or its background receipt.";
    }

    /** 一段程序能做 API 里的任何事(拆、杀、放、丢),什么都可能发生:按最保守的写。 */
    @Override
    public ToolHints hints() {
        return new ToolHints("Run " + ScriptEngine.IN_USE.language() + " program", false, true, false, true);
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Schema.object()
                .string(CODE, "The program.")
                .string(DESCRIPTION, "A clear, concise line, in active voice, saying what this program does, a few "
                        + "words: \"Mine the iron vein to the east\". Your owner reads it on the panel; write it in "
                        + "the language you speak with them (see # Speaking in the system prompt).")
                .optionalBool(RUN_IN_BACKGROUND, "Set to true to run the program in the background: the call returns at "
                        + "once and its receipt arrives later as a program_ended event. Default false.")
                .build();
    }

    /** 面板上这次调用读作什么:它自己写的那一句。 */
    @Override
    public String summary(JsonObject args) {
        JsonElement line = args.get(DESCRIPTION);
        return line != null && line.isJsonPrimitive() ? line.getAsString().replaceAll("\\s+", " ").strip() : "";
    }

    /** 程序只由派发器跑(见类注释),调到这里是接线错了。 */
    @Override
    public void invoke(ToolCall call) {
        throw new IllegalStateException(name() + " runs through a dispatcher (SerialCalls), not through invoke");
    }

    /**
     * 这次调用里写的程序与它做什么的那一句。
     *
     * @param arguments 模型写的参数 JSON
     * @throws IllegalArgumentException 参数不是 JSON、程序或那一句没写(或空白、不是字符串)、放后台那一项不是布尔、或多写了别的
     */
    public static Program parse(String arguments) {
        JsonObject args;
        try {
            args = JsonParser.parseString(arguments).getAsJsonObject();
        } catch (RuntimeException notJson) {
            throw new IllegalArgumentException("invalid arguments JSON: " + notJson.getMessage());
        }
        for (String key : args.keySet()) {
            if (!key.equals(CODE) && !key.equals(DESCRIPTION) && !key.equals(RUN_IN_BACKGROUND)) {
                throw new IllegalArgumentException("unknown argument '" + key + "'; this takes: " + CODE + ", "
                        + DESCRIPTION + ", " + RUN_IN_BACKGROUND);
            }
        }
        return new Program(text(args, CODE, "the program, as a string"),
                text(args, DESCRIPTION, "what the program does, in a few words"), background(args));
    }

    private static boolean background(JsonObject args) {
        JsonElement value = args.get(RUN_IN_BACKGROUND);
        if (value == null) {
            return false;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("argument '" + RUN_IN_BACKGROUND + "' must be true or false");
        }
        return value.getAsBoolean();
    }

    private static String text(JsonObject args, String key, String what) {
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank()) {
            throw new IllegalArgumentException("argument '" + key + "' is missing: " + what);
        }
        return value.getAsString();
    }

    /** 一段等回执的程序写成这个工具的一次调用的参数。 */
    public static JsonObject args(String code, String description) {
        JsonObject args = new JsonObject();
        args.addProperty(CODE, code);
        args.addProperty(DESCRIPTION, description);
        return args;
    }

    /** 一段放在后台的程序写成这个工具的一次调用的参数。 */
    public static JsonObject backgroundArgs(String code, String description) {
        JsonObject args = args(code, description);
        args.addProperty(RUN_IN_BACKGROUND, true);
        return args;
    }
}
