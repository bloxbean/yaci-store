package com.bloxbean.cardano.yaci.store.admin.cli.common;

import org.springframework.boot.SpringBootExceptionReporter;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Spring Shell wraps command exceptions. Snapshot commands have already reported
 * CommandFailedException, and Spring Boot finds its exit code in the cause chain.
 */
public class ExitCodeExceptionReporter implements SpringBootExceptionReporter {

    public ExitCodeExceptionReporter(ConfigurableApplicationContext context) {
    }

    @Override
    public boolean reportException(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CommandFailedException) {
                return true;
            }
        }
        return false;
    }
}
