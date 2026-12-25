package com.abyssredemption.absbackup;

import net.minecraft.network.chat.Component;

import java.io.IOException;

public final class BackupProblem extends IOException {
    private static final long serialVersionUID = 1L;

    private final Component reason;

    public BackupProblem(String key, String fallback, Object... arguments) {
        this(null, key, fallback, arguments);
    }

    public BackupProblem(Throwable cause, String key, String fallback, Object... arguments) {
        super(fallback.formatted(arguments), cause);
        reason = Component.translatableWithFallback("absbackup.error." + key, fallback, arguments);
    }

    public static Component feedback(Throwable error) {
        Component detail;
        if (error instanceof BackupProblem problem) {
            detail = problem.reason;
        } else {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            detail = Component.literal(message.substring(0, Math.min(message.length(), 220)));
        }
        return Component.translatableWithFallback("absbackup.failed", "Operation failed. %s", detail);
    }
}
