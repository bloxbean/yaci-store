package com.bloxbean.cardano.yaci.store.admin.cli.common;

/**
 * Thrown by a command after it has already printed why it failed, so the process exits non-zero
 * without a second message. Scripts and automation depend on the exit code.
 */
public class CommandFailedException extends RuntimeException {

    public static final int EXIT_CODE = 1;

    public CommandFailedException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Spring Shell 4 wraps the exception a command throws, so look through the causes. */
    public static boolean isCause(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof CommandFailedException)
                return true;
        }
        return false;
    }
}
