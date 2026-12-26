package com.dwinovo.numen.api.sdk;

import java.util.Objects;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import com.dwinovo.numen.api.entity.NumenPlayer;

/** 内容包提供给单人游戏主人面板的固定程序。调用方不能提交任意文本。 */
public final class WorkControls {
    private WorkControls() {}

    public interface Commands {
        String follow();
        String take(String item, int count, int x, int y, int z);
        String report();
        default Partner partner() { return null; }
        /** 整句识别，返回已登记的查询或主人快捷指令。不得拼接原句生成脚本。 */
        default String quickQuestion(String text) { return null; }
    }

    /** 每个本地座位一份，指令、观察和完成回执均在集成服务器线程。 */
    public interface Partner {
        Reply command(ServerPlayer owner, NumenPlayer her, String request, boolean idle);
        Reply observe(ServerPlayer owner, NumenPlayer her, boolean idle);
        Component finished(boolean ok, Object returned);
        void close();
        boolean observing();
        /** 返回纯文本界面组件，不能将自然语言转换为可执行脚本。 */
        default Component answer(ServerPlayer owner, NumenPlayer her, String question) { return null; }
    }

    /** 只接受已登记插件生成的固定程序。正文用于本地显示。 */
    public record Reply(Component text, String program) {
        public Reply(Component text) { this(text, null); }
    }

    private static volatile Commands commands;

    public static void install(Commands value) {
        commands = Objects.requireNonNull(value);
    }

    public static Commands get() {
        return commands;
    }
}
