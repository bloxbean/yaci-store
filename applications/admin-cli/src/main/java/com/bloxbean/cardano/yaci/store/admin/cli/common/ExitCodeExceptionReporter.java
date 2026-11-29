package com.bloxbean.cardano.yaci.store.admin.cli.common;

import org.springframework.boot.SpringBootExceptionReporter;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A failed command has already printed its failure, so report Spring Shell's exception for it as handled
 * and keep Spring Boot from logging it as "Application run failed" with a stack trace. Every other
 * startup failure is still logged.
 */
public class ExitCodeExceptionReporter implements SpringBootExceptionReporter {

    public ExitCodeExceptionReporter(ConfigurableApplicationContext context) {
    }

    @Override
    public boolean reportException(Throwable failure) {
        return CommandFailedException.isCause(failure);
    }
}
