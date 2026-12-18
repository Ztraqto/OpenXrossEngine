package com.ztraqto.openxross.core.command;

import java.util.Objects;

/**
 * A {@code /apply} failure caused by what the user supplied (code, file or
 * permissions), as opposed to an internal engine error. It carries a locale key
 * so callers never have to match on exception message text.
 */
final class ApplyInputException extends RuntimeException {

    enum Reason {
        /** The caller lacks Manage Server for a server-scoped code. */
        MANAGE_SERVER("cmd.apply.error.manage-server"),
        /** The attachment has an unsupported file name. */
        INVALID_FILE("cmd.apply.error.invalid-file"),
        /** The attachment (declared or actual) exceeds the size limit. */
        FILE_TOO_LARGE("cmd.apply.error.file-too-large"),
        /** The code is malformed, expired, replaced, or carries values the Editor service rejected. */
        INVALID_CODE("cmd.apply.error.invalid-code");

        private final String messageKey;

        Reason(String messageKey) {
            this.messageKey = messageKey;
        }

        String messageKey() {
            return messageKey;
        }
    }

    private final Reason reason;

    ApplyInputException(Reason reason) {
        this(reason, null);
    }

    ApplyInputException(Reason reason, Throwable cause) {
        super("apply rejected: " + Objects.requireNonNull(reason, "reason"), cause);
        this.reason = reason;
    }

    Reason reason() {
        return reason;
    }
}
