package com.ztraqto.openxross.core;

import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;

import java.util.EnumSet;

/** Helpers for engine replies that may contain user-supplied text. */
public final class MentionSafety {
    static final int MAX_ECHO_LENGTH = 32;
    private static final String ZERO_WIDTH_SPACE = "​";

    private MentionSafety() {
    }

    /** Message data whose {@code allowed_mentions} is empty: no user, role, @everyone or @here ping. */
    public static MessageCreateData noMentions(String text) {
        return new MessageCreateBuilder()
                .setContent(text)
                .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class))
                .build();
    }

    /**
     * Neutralises user text before it is echoed: truncates it, escapes Markdown,
     * and breaks mention syntax ({@code @everyone}, {@code <@id>}, {@code <#id>},
     * {@code <@&id>}) with a zero-width space so it is not rendered as a mention
     * even where {@code allowed_mentions} cannot be set (for example localized
     * templates reused elsewhere).
     */
    public static String sanitizeEcho(String userText) {
        if (userText == null) return "";
        String value = userText.strip();
        if (value.codePointCount(0, value.length()) > MAX_ECHO_LENGTH) {
            value = value.substring(0, value.offsetByCodePoints(0, MAX_ECHO_LENGTH)) + "…";
        }
        value = MarkdownSanitizer.escape(value);
        return value.replace("@", "@" + ZERO_WIDTH_SPACE)
                .replace("<", "<" + ZERO_WIDTH_SPACE)
                .replace("#", "#" + ZERO_WIDTH_SPACE);
    }
}
