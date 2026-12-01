package com.bloxbean.cardano.yaci.store.admin.cli.common;

import org.springframework.boot.ExitCodeGenerator;

/**
 * Thrown by a command after it has already printed why it failed, so the process exits non-zero
 * without a second message. Scripts and automation depend on the exit code.
 */
public class CommandFailedException extends RuntimeException implements ExitCodeGenerator {

    public static final int EXIT_CODE = 1;
    /** Invalid command line (unknown or missing option), as Spring Shell 3 returned. */
    public static final int USAGE_EXIT_CODE = 2;

    private final int exitCode;

    public CommandFailedException(String message, Throwable cause) {
        this(message, cause, EXIT_CODE);
    }

    public CommandFailedException(String message, Throwable cause, int exitCode) {
        super(message, cause);
        this.exitCode = exitCode;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
