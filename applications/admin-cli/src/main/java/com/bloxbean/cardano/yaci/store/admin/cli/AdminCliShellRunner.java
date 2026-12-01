package com.bloxbean.cardano.yaci.store.admin.cli;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.shell.core.ShellRunner;

import java.util.Arrays;

/**
 * Runs a command given on the command line ({@code admin-cli rollback-data --epoch 450}) and exits, or opens the
 * interactive shell when there is no command (only Spring Boot properties, or nothing), as Spring Shell 3 did. Spring Shell 4 picks one runner from
 * {@code spring.shell.interactive.enabled} and ignores the arguments in interactive mode.
 * Registered as {@code springShellApplicationRunner}, which replaces Spring Shell's own runner.
 */
public class AdminCliShellRunner implements ApplicationRunner {
    private final ShellRunner interactiveRunner;
    private final ShellRunner commandRunner;

    public AdminCliShellRunner(ShellRunner interactiveRunner, ShellRunner commandRunner) {
        this.interactiveRunner = interactiveRunner;
        this.commandRunner = commandRunner;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        // Spring Boot reads its own --key=value properties (--spring.config.additional-location=...); they are not
        // part of the command.
        String[] commandArgs = Arrays.stream(args.getSourceArgs())
                .filter(arg -> !isSpringProperty(arg))
                .map(AdminCliShellRunner::quote)
                .toArray(String[]::new);
        if (commandArgs.length == 0) {
            interactiveRunner.run(commandArgs);
            return;
        }

        int last = commandArgs.length - 1;
        // Use the built-in help command to render options from Shell 4's command metadata.
        if (("--help".equals(commandArgs[last]) || "-h".equals(commandArgs[last]))
                && Arrays.stream(commandArgs, 0, last).noneMatch(arg -> arg.startsWith("-"))) {
            System.arraycopy(commandArgs, 0, commandArgs, 1, last);
            commandArgs[0] = "help";
        }
        commandRunner.run(commandArgs);
    }

    /**
     * A Spring Boot property argument: {@code --name=value} whose name has a dot. Command options never do.
     */
    static boolean isSpringProperty(String arg) {
        int equals = arg.indexOf('=');
        return arg.startsWith("--") && equals > 2 && arg.substring(2, equals).contains(".");
    }

    /**
     * Spring Shell 4 joins the arguments with spaces and splits the line again, so an argument with a space
     * ({@code --rollback-files "file:/my dir/r.yml"}) is quoted, as Spring Shell 3 did.
     */
    static String quote(String arg) {
        if (!arg.isEmpty() && (!arg.matches(".*\\s.*") || (arg.length() >= 2 && arg.startsWith("\"") && arg.endsWith("\""))))
            return arg;
        return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
