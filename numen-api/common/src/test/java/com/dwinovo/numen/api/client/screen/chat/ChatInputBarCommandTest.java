package com.dwinovo.numen.api.client.screen.chat;

import com.dwinovo.numen.api.agent.provider.Picture;
import com.dwinovo.numen.api.client.agent.CompanionView;
import com.dwinovo.numen.api.client.ui.KeyCodes;
import com.dwinovo.numen.api.client.data.ClientPrefs;
import com.dwinovo.numen.api.client.ui.part.Composer;
import net.minecraft.client.resources.language.NumenTestLanguage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 输入行上:斜杠开头的是命令、交给命令层,不当话发出去;别的话照常发出去。 */
class ChatInputBarCommandTest {

    private static final UUID HER = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /** 回主人的话按语言键写,单测里装上英文才读得到它说了什么。 */
    @BeforeAll
    static void english() {
        NumenTestLanguage.install();
    }

    /** 记下输入行交给宿主的两样东西:说出去的话、命令的回话。 */
    private static final class Host implements ChatInputBar.Host {
        final CompanionView loop;
        final List<String> sent = new ArrayList<>();
        final List<String> replies = new ArrayList<>();
        final List<String> failures = new ArrayList<>();

        Host(CompanionView loop) {
            this.loop = loop;
        }

        @Override public boolean onSend(String text) { sent.add(text); return true; }
        @Override public void onAbort() { }
        @Override public boolean canAbort() { return false; }
        @Override public String hint() { return ""; }
        @Override public CompanionView loop() { return loop; }
        @Override public void onCommandReply(String reply) { replies.add(reply); }
        @Override public void onAttachRejected(String reason) { failures.add(reason); }
    }

    private static ChatInputBar bar(Host host) {
        ChatInputBar bar = new ChatInputBar(host, EnumSet.of(ChatInputBar.Key.SEND), Composer.FIELD);
        bar.build(0, 0, 200, 20);
        return bar;
    }

    private static void type(ChatInputBar bar, String text) {
        bar.setText(text);
        bar.keyPressed(KeyCodes.ENTER, 0);
    }

    @Test
    void protectedEnterDoesNotSendTextOrDispatchACommandAndKeepsFocus() {
        boolean before = ClientPrefs.safeEnter();
        try {
            ClientPrefs.setSafeEnter(true);
            Host host = new Host(new CompanionView(HER, null, feed -> { }));
            ChatInputBar bar = bar(host);
            type(bar, "先选词🙂");
            assertTrue(bar.isFieldFocused());
            assertEquals("先选词🙂", bar.text());
            assertTrue(host.sent.isEmpty());
            bar.keyPressed(KeyCodes.ENTER, KeyCodes.MOD_CTRL);
            assertEquals(List.of("先选词🙂"), host.sent);
            type(bar, "/nosuchthing");
            assertEquals("/nosuchthing", bar.text());
            assertTrue(host.replies.isEmpty());
        } finally {
            ClientPrefs.setSafeEnter(before);
        }
    }

    @Test
    void protectedCommandCompletionNeedsAnExplicitSendAfterFilling() {
        boolean before = ClientPrefs.safeEnter();
        try {
            ClientPrefs.setSafeEnter(true);
            Host host = new Host(new CompanionView(HER, null, feed -> { }));
            ChatInputBar bar = bar(host);
            type(bar, "/jo");
            assertEquals("/jobs", bar.text());
            bar.keyPressed(KeyCodes.ENTER, 0);
            assertEquals("/jobs", bar.text());
            assertTrue(host.replies.isEmpty());
            bar.keyPressed(KeyCodes.ENTER, KeyCodes.MOD_CTRL);
            assertEquals(1, host.replies.size());
            assertTrue(host.sent.isEmpty());
            assertEquals("", bar.text());
        } finally {
            ClientPrefs.setSafeEnter(before);
        }
    }

    @Test
    void plainWordsStillGoOut() {
        Host host = new Host(new CompanionView(HER, null, feed -> { }));
        type(bar(host), "大家好");
        assertEquals(List.of("大家好"), host.sent);
        assertTrue(host.replies.isEmpty(), host.replies.toString());
    }

    @Test
    void queueRejectionKeepsTheDraftQuotePicturesAndKeyboardFocus() {
        Host host = new Host(new CompanionView(HER, null, feed -> { }));
        ChatInputBar bar = bar(host);
        var original = new Picture("image/png", new byte[] {1, 2});
        bar.setText("  这张图  ");
        bar.quote("主人", "前一句");
        bar.restoreAttachments(List.of(original));
        assertTrue(bar.isFieldFocused());
        bar.beginPictureSend().accept(new IllegalStateException("queue rejected"));
        assertEquals(List.of("queue rejected"), host.failures);
        assertEquals("  这张图  ", bar.text());
        assertEquals(new ChatInputBar.QuoteState("主人", "前一句"), bar.quoteState());
        assertEquals(List.of(original), bar.attachments());
        assertTrue(bar.isFieldFocused());

        bar.beginPictureSend().accept(null);
        assertEquals("", bar.text());
        assertNull(bar.quoteState());
        assertTrue(bar.attachments().isEmpty());
        assertTrue(bar.isFieldFocused());
    }

    @Test
    void delayedConfirmationLeavesNewTextQuoteAndReattachedPictureAlone() {
        ChatInputBar bar = bar(new Host(new CompanionView(HER, null, feed -> { })));
        var original = new Picture("image/png", new byte[] {1, 2});
        bar.setText("这张图");
        bar.quote("主人", "前一句");
        bar.restoreAttachments(List.of(original));
        var confirm = bar.beginPictureSend();
        bar.setText("下一句话");
        bar.quote("同伴", "新引用");
        bar.restoreAttachments(List.of(original));
        confirm.accept(null);
        assertEquals("下一句话", bar.text());
        assertEquals(new ChatInputBar.QuoteState("同伴", "新引用"), bar.quoteState());
        assertEquals(List.of(original), bar.attachments());
        assertTrue(bar.isFieldFocused());
    }

    @Test
    void facingOneCompanionTheCommandLayerAnswersAsBefore() {
        Host host = new Host(new CompanionView(HER, null, feed -> { }));
        type(bar(host), "/nosuchthing");
        assertTrue(host.sent.isEmpty(), host.sent.toString());
        assertEquals(1, host.replies.size());
        String reply = host.replies.get(0);
        assertNotNull(reply);
        assertTrue(reply.contains("/nosuchthing"), reply);
    }
}
