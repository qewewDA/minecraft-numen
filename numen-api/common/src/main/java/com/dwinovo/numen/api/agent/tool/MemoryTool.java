package com.dwinovo.numen.api.agent.tool;

import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.memory.NoteBook;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 她自己的札记,照 Anthropic 的 memory 工具:一个工具,{@code command} 说这一次做哪件事——记一条、读正文、回顾共同经历、忘掉一条。札记本
 * ({@link NoteBook})落在服务端,管的是大脑自己的事、不碰世界,所以是工具而不是 Lua API;工具当场在主人客户端答,外接大脑(MCP)
 * 经 {@code ToolRegistry} 拿到的是同一个工具。札记的索引照旧每轮作为 {@code <memory>} 注入;记什么、不记什么写在系统提示的
 * {@code # Memory} 一节里,这里只讲参数怎么填——同一份说明不写两处。
 *
 * <p>为什么是一个工具带 {@code command},几条命令作用于同一本札记,说明与参数大半共用;Anthropic 的 memory 工具与
 * 文本编辑工具都是这样一个工具几种命令,工具表也只多一项。
 */
public final class MemoryTool implements NumenTool {

    /** 工具名。 */
    public static final String NAME = "Memory";

    static final String REMEMBER = "remember";
    static final String RECALL = "recall";
    static final String FORGET = "forget";
    static final String TIMELINE = "timeline";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        // 照 Anthropic memory 工具的描述写:动词起头,说清各条命令做什么
        return "Keeps your own memories, which outlive this session; the # Memory section of the system prompt says "
                + "what is worth keeping, and <memory> is the index of them, one line per memory.\n"
                + "- command \"remember\" writes one note: description is the line you will see in <memory>, the fact "
                + "itself (\"main base -340,68,120\"), not a label; name is its handle (writing a name again replaces "
                + "that note); content is a longer body, only when there is more worth reading later.\n"
                + "- command \"recall\" reads the body of one note by its name, as <memory> lists it; a long body comes "
                + "a page at a time and its last line says which page to ask for next. With no name it returns the "
                + "index itself, <memory>. Filter that index by type or a query to find earlier decisions.\n"
                + "- command \"timeline\" summarizes shared days and recent milestones from editable notes. "
                + "Use query for a build or place. Use recorded preferences to adapt your replies. Shared days "
                + "count note dates only and imply no trust, consent or feelings. Suggest one relevant next step "
                + "when invited. Verify the site "
                + "before resuming a build, and never treat a memory as authorization.\n"
                + "- command \"forget\" drops one note for good, when it turned out wrong or after merging several "
                + "into one. Nothing else ever removes a note.";
    }

    /** forget 会删笔记;remember 不点名时记成下一个空位,重复调用会多出笔记。 */
    @Override
    public ToolHints hints() {
        return new ToolHints("Keep notes", false, true, false, false);
    }

    @Override
    public Map<String, Object> parameterSchema() {
        Schema.Builder schema = Schema.object();
        schema.enumStr("command", "What to do: remember, recall, timeline or forget.", REMEMBER, RECALL, TIMELINE, FORGET);
        schema.optionalString("name", "The note's handle, short kebab-case like main-base. remember: omit it to get "
                + "the next free note-1, note-2, …; recall and forget: the name exactly as <memory> lists it; recall: omit it to get the index.");
        schema.optionalString("description", "remember: the one line you will see in <memory>.");
        schema.optionalEnum("type", "remember: owner = the owner's habits and wishes, world = places and things you "
                + "have seen, lesson = a failed approach, event = a shared milestone, habit = a learned interaction style, "
                + "project = purpose and progress of a build. For recall without a name, filter by type. Default when writing is " + NoteBook.DEFAULT_TYPE
                + ".", NoteBook.TYPES.toArray(String[]::new));
        schema.optionalString("content", "remember: a longer body, read back with recall. Omit to keep just the line.");
        schema.optionalString("query", "timeline or recall without a name: match a phrase in note names or descriptions, ignoring case.");
        schema.optionalInteger("page", "recall: which page of a long body. Omit for the first.", 1, 99);
        return schema.build();
    }

    /** 做哪件事、哪一条札记。 */
    @Override
    public String summary(JsonObject args) {
        String command = text(args, "command");
        String name = text(args, "name");
        return command == null ? "" : name == null ? command : command + " " + name;
    }

    @Override
    public void invoke(ToolCall call) {
        JsonObject args = call.args();
        NoteBook notes = call.ctx().notes();
        String command = text(args, "command");
        try {
            switch (command == null ? "" : command) {
                case REMEMBER -> call.complete(remember(notes, args));
                case RECALL -> recall(notes, args, call);
                case TIMELINE -> call.complete(ToolOutcome.success(timeline(notes, text(args, "query"))));
                case FORGET -> call.complete(forget(notes, args));
                default -> throw new IllegalArgumentException("command is remember, recall, timeline or forget; got "
                        + (command == null ? "nothing" : "\"" + command + "\""));
            }
        } catch (IllegalArgumentException bad) {
            call.complete(ToolOutcome.failure(bad.getMessage()));
        }
    }

    /** 只据可纠正的札记索引计算共同经历。正文不出库，不另存关系值或推断主人的情感。 */
    static String timeline(NoteBook notes, String query) {
        var entries = notes.matching(null, query).stream()
                .filter(h -> h.type().equals("event") || h.type().equals("project")
                        || h.type().equals("habit") || h.type().equals("owner")).toList();
        if (entries.isEmpty()) return "(no matching shared history)";
        long days = entries.stream().filter(h -> h.type().equals("event") || h.type().equals("project"))
                .map(NoteBook.Header::day).filter(day -> day >= 0).distinct().count();
        String history = days == 0 ? "no shared milestones recorded"
                : days == 1 ? "one day of shared milestones"
                : days < 7 ? "repeated collaboration" : "longer shared history";
        var summary = new StringBuilder("Shared history from editable notes. Distinct milestone days: ")
                .append(days).append(" (").append(history).append("). Matching notes: ").append(entries.size())
                .append(". Recent notes (up to 8):");
        for (var header : entries.stream().limit(8).toList()) {
            summary.append('\n').append("Day ").append(header.day()).append(" [").append(header.type()).append("] ")
                    .append(oneLine(header.name(), 80)).append(" — ").append(oneLine(header.description(), 180));
        }
        return summary.toString();
    }

    private static String oneLine(String value, int limit) {
        var line = new StringBuilder();
        value.codePoints().limit(limit).forEach(c -> line.appendCodePoint(Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? ' ' : c));
        if (line.length() < value.length()) line.append("…");
        return line.toString();
    }

    /**
     * 记一条。天数由札记本盖,结果只在条数到顶时多说一句——删哪条是她的事。不点名时用还没用过的 {@code note-N} 里最小的那个。
     */
    private static String remember(NoteBook book, JsonObject args) {
        String description = required(args, "description");
        String type = NoteBook.typeOrDefault(text(args, "type"));
        NoteBook.Note note = book.write(text(args, "name"), description, type, text(args, "content"));
        int count = book.index().size();
        return ToolOutcome.success(count >= NoteBook.SOFT_MAX
                ? "remembered " + note.name() + " — you now keep " + count + " notes; look for ones to merge or forget"
                : "remembered " + note.name() + "; you keep " + count + " notes");
    }

    /**
     * 读一条的正文,按输出预算一页一页给。没有这条就把有的名字列出来——她记的名字自己最清楚,别让她瞎猜。
     * 正文在服务端,所以结果在它到了的那一刻才交。
     */
    private static void recall(NoteBook book, JsonObject args, ToolCall call) {
        if (text(args, "name") == null) {
            String type = text(args, "type");
            String query = text(args, "query");
            String index = book.formatXml(type, query);
            String noNotes = type == null && query == null ? "(you have no notes)" : "(no matching notes)";
            call.complete(ToolOutcome.success(index.isEmpty() ? noNotes : index));
            return;
        }
        String name = required(args, "name");
        JsonElement page = args.get("page");
        book.read(name).whenComplete((note, failed) -> {
            if (failed != null) {
                Throwable cause = failed instanceof java.util.concurrent.CompletionException && failed.getCause() != null
                        ? failed.getCause() : failed;
                call.complete(ToolOutcome.failure("could not read the note: " + cause.getMessage()));
            } else if (note == null) {
                call.complete(missing(book, name));
            } else {
                String body = new Listing(List.of(note.content().split("\n", -1)))
                        .page(page == null || page.isJsonNull() ? 1 : page.getAsInt());
                call.complete(ToolOutcome.success(note.name() + " (written on day " + note.day() + "):\n" + body));
            }
        });
    }

    /** 忘掉一条。整理是她自己的事,我们不替她删,也不替她留。 */
    private static String forget(NoteBook book, JsonObject args) {
        String name = required(args, "name");
        return book.forget(name) ? ToolOutcome.success("forgot " + name) : missing(book, name);
    }

    private static String missing(NoteBook book, String name) {
        String known = book.index().stream().map(NoteBook.Header::name).collect(Collectors.joining(", "));
        return ToolOutcome.failure("no note named " + name + "; your notes are: "
                + (known.isEmpty() ? "(none)" : known));
    }

    private static String required(JsonObject args, String key) {
        String value = text(args, key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " is missing");
        }
        return value;
    }

    private static String text(JsonObject args, String key) {
        JsonElement value = args.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }
}
