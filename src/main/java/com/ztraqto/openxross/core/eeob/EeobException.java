package com.ztraqto.openxross.core.eeob;

import java.io.IOException;

/** EEOB failure. Messages never contain secret values. */
public final class EeobException extends IOException {
    public EeobException(String message) {
        super(message);
    }

    public EeobException(String message, Throwable cause) {
        super(message, cause);
    }
}
