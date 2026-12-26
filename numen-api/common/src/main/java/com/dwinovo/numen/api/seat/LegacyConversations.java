package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.database.LegacySavedData;
import com.dwinovo.numen.api.db.Step;
import com.dwinovo.numen.api.db.Tx;
import com.dwinovo.numen.api.entity.RosterLegacy;
import com.dwinovo.numen.api.records.StreamBook;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 数据库之前的对话记录({@code <存档>/numen/conversations/<会话 uuid>.jsonl},一行一条 JSON)导进 {@link StreamBook}:{@link StreamBook#schema} 的第二步,
 * 表第一次建好之后只跑一次。文件名只有会话 id,哪只同伴的会话只有旧名册({@code numen_companions}) 里每只同伴当时的 {@code conversation} 知道,
 * 所以只导各同伴的当前会话;清空上下文之前的旧会话文件属于谁已经不可考,留在磁盘上不动。旧文件都不删。
 *
 * <p>读不成 JSON 对象的行跳过,每个文件记一行说跳过了几行;其余的行原样(同一份 {@link HerRecord#newRow})进库。名册文件不存在(新世界)什么也不做。
 */
public final class LegacyConversations implements Step {

    /** 旧会话文件所在的目录在 Numen 目录里的名字。 */
    private static final String DIRECTORY = "conversations";
    /** 单批写入行数上限,避免大会话文件把全部记录一次攒在内存里。 */
    private static final int IMPORT_BATCH = 256;

    private final LegacySavedData saved;
    private final Path conversations;
    private final com.dwinovo.numen.api.home.Homes homes;

    /**
     * @param saved    世界存档的存档数据:旧名册在这里
     * @param numenDir 世界存档里的 Numen 目录:旧会话文件在它的 {@code conversations/} 下
     */
    public LegacyConversations(LegacySavedData saved, Path numenDir) {
        this(saved, numenDir, null);
    }

    public LegacyConversations(LegacySavedData saved, Path numenDir, com.dwinovo.numen.api.home.Homes homes) {
        this.homes = homes;
        this.saved = saved;
        this.conversations = numenDir.resolve(DIRECTORY);
    }

    @Override
    public void apply(Tx tx) {
        saved.read(RosterLegacy.DATA_NAME).ifPresent(roster -> {
            RosterLegacy.Saved previous = RosterLegacy.decode(roster);
            for (Map.Entry<UUID, RosterLegacy.Old> companion : previous.companions().entrySet()) {
                UUID session = companion.getValue().conversation();
                if (session != null) {
                    importSession(tx, companion.getKey().toString(), session.toString());
                } else if (homes != null && homes.isHost(companion.getValue().entry().owner())) {
                    // 本机聊天只属于房主和写下它的世界，联机玩家与专用服不读。
                    String who = companion.getKey().toString();
                    if (StreamBook.current(tx, who).isPresent()) continue;
                    Path client = homes.server().dir().resolveSibling("companions").resolve(who);
                    List<JsonObject> rows = Token3Chat.read(client, previous.worldId());
                    if (!rows.isEmpty()) {
                        String id = UUID.randomUUID().toString();
                        StreamBook.begin(tx, who, id, System.currentTimeMillis());
                        StreamBook.append(tx, id, rows.stream().map(HerRecord::newRow).toList());
                    }
                }
            }
        });
    }

    /** 这一只的当前会话:库里已经有她的会话就是跑过了,跳过。 */
    private void importSession(Tx tx, String companion, String session) {
        if (StreamBook.current(tx, companion).isPresent()) {
            return;
        }
        StreamBook.begin(tx, companion, session, System.currentTimeMillis());
        Path file = conversations.resolve(session + ".jsonl");
        if (!Files.isRegularFile(file)) {
            return;
        }
        List<StreamBook.NewRow> batch = new ArrayList<>(IMPORT_BATCH);
        int imported = 0;
        int skipped = 0;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    if (JsonParser.parseString(line) instanceof JsonObject row) {
                        batch.add(HerRecord.newRow(row));
                        if (batch.size() >= IMPORT_BATCH) {
                            StreamBook.append(tx, session, batch);
                            imported += batch.size();
                            batch.clear();
                        }
                        continue;
                    }
                } catch (JsonParseException unreadable) {
                    // 和不是 JSON 对象的行一样跳过,下面一起记账
                }
                skipped++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the conversation " + file, e);
        }
        if (!batch.isEmpty()) {
            StreamBook.append(tx, session, batch);
            imported += batch.size();
            batch.clear();
        }
        if (skipped > 0) {
            Constants.LOG.warn("[numen-convo] skipped {} unreadable line(s) importing {}", skipped, file.getFileName());
        }
        Constants.LOG.info("[numen-convo] imported {} row(s) of {} for {}", imported, session, companion);
    }
}
