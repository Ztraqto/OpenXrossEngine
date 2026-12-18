package com.ztraqto.openxross.core.eeob;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Summary of one EEOB generation change, delivered to the log, the audit file and
 * the bot administrators. Contains file names and key paths only, never values.
 */
public record EeobNotice(
        long generation,
        boolean initial,
        String host,
        String protection,
        List<FileChange> changes,
        Set<String> recipientIds
) {
    private static final int DISCORD_LIMIT = 1900;

    public record FileChange(String name, String kind, List<String> keys) {
    }

    public EeobNotice {
        changes = List.copyOf(changes);
        recipientIds = Set.copyOf(recipientIds);
    }

    /** Discord DM text (Japanese and English). */
    public String message() {
        return render(true);
    }

    /**
     * Log text, English only: Windows consoles and redirected logs often do not use
     * UTF-8, and a garbled security notice is easy to overlook.
     */
    public String logMessage() {
        return render(false);
    }

    private String render(boolean japanese) {
        List<String> lines = new ArrayList<>();
        String english = initial ? "Configuration encrypted" : "Encrypted configuration updated";
        lines.add("[OpenXross EEOB] " + (japanese
                ? (initial ? "設定ファイルを暗号化しました" : "暗号化設定を更新しました") + " / " + english
                : english));
        lines.add("Host: " + host + " / Generation: " + generation);
        lines.add("Key protection: " + protection);
        for (FileChange change : changes) {
            String keys = change.keys().isEmpty() ? "" : ": " + String.join(", ", change.keys());
            lines.add("- " + change.name() + " (" + change.kind() + ")" + keys);
        }
        if (!initial) {
            if (japanese) lines.add("心当たりがない場合は、エンジンを停止して --eeob-rollback で前の世代に戻してください。");
            lines.add("If you did not make this change, stop the engine and run --eeob-rollback.");
        }
        String text = String.join("\n", lines);
        return text.length() <= DISCORD_LIMIT ? text : text.substring(0, DISCORD_LIMIT) + "\n...";
    }
}
