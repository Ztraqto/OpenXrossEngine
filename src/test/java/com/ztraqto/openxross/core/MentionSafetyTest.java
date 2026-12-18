package com.ztraqto.openxross.core;

import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MentionSafetyTest {

    @Test
    void repliesDisableEveryMentionType() {
        MessageCreateData data = MentionSafety.noMentions("不明な操作です: @everyone <@123> <@&456>");
        assertTrue(data.getAllowedMentions().isEmpty());
        assertTrue(data.getMentionedUsers().isEmpty());
        assertTrue(data.getMentionedRoles().isEmpty());
    }

    @Test
    void echoedTextCannotFormMentions() {
        String echoed = MentionSafety.sanitizeEcho("@everyone");
        assertFalse(echoed.contains("@everyone"));
        assertFalse(MentionSafety.sanitizeEcho("<@123456789>").contains("<@"));
        assertFalse(MentionSafety.sanitizeEcho("<@&42>").contains("<@&"));
        assertFalse(MentionSafety.sanitizeEcho("<#42>").contains("<#"));
        assertFalse(MentionSafety.sanitizeEcho("@here").contains("@here"));
    }

    @Test
    void echoedTextIsBoundedAndMarkdownEscaped() {
        String longInput = "x".repeat(500);
        String echoed = MentionSafety.sanitizeEcho(longInput);
        assertTrue(echoed.length() <= MentionSafety.MAX_ECHO_LENGTH + 1);
        assertFalse(MentionSafety.sanitizeEcho("**bold**").contains("**bold**"));
        assertEquals("", MentionSafety.sanitizeEcho(null));
        assertEquals("sync-global", MentionSafety.sanitizeEcho("sync-global"));
    }
}
