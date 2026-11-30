package com.bloxbean.cardano.yaci.store.admin.cli.common;

import org.springframework.boot.ExitCodeGenerator;

/**
 * Thrown by a command after it has already printed why it failed, so the process exits non-zero
 * without a second message. Scripts and automation depend on the exit code.
 */
public class CommandFailedException extends RuntimeException implements ExitCodeGenerator {

    public static final int EXIT_CODE = 1;

    public CommandFailedException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override
    public int getExitCode() {
        return EXIT_CODE;
    }
}
