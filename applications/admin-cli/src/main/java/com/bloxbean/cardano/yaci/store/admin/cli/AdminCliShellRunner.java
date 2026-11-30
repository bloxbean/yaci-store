package com.bloxbean.cardano.yaci.store.admin.cli;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.shell.core.ShellRunner;

import java.util.Arrays;

/**
 * Runs a command given on the command line ({@code admin-cli rollback-data --epoch 450}) and exits, or opens the
 * interactive shell when there are no arguments, as Spring Shell 3 did. Spring Shell 4 picks one runner from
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
        String[] sourceArgs = args.getSourceArgs();
        if (sourceArgs.length == 0) {
            interactiveRunner.run(sourceArgs);
            return;
        }

        String[] commandArgs = Arrays.stream(sourceArgs).map(AdminCliShellRunner::quote).toArray(String[]::new);
        int last = commandArgs.length - 1;
        // Use the built-in help command to render options from Shell 4's command metadata.
        if (last > 0 && ("--help".equals(commandArgs[last]) || "-h".equals(commandArgs[last]))
                && Arrays.stream(commandArgs, 0, last).noneMatch(arg -> arg.startsWith("-"))) {
            System.arraycopy(commandArgs, 0, commandArgs, 1, last);
            commandArgs[0] = "help";
        }
        commandRunner.run(commandArgs);
    }

    /**
     * Spring Shell 4 joins the arguments with spaces and splits the line again, so an argument with a space
     * ({@code --rollback-files "file:/my dir/r.yml"}) is quoted, as Spring Shell 3 did.
     */
    static String quote(String arg) {
        if (!arg.matches(".*\\s.*") || (arg.length() >= 2 && arg.startsWith("\"") && arg.endsWith("\"")))
            return arg;
        return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
