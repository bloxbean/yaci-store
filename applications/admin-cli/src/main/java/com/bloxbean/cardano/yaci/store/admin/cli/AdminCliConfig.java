package com.bloxbean.cardano.yaci.store.admin.cli;

import com.bloxbean.cardano.yaci.store.admin.cli.common.CommandFailedException;
import com.bloxbean.cardano.yaci.store.admin.cli.common.ConsoleWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.shell.core.NonInteractiveShellRunner;
import org.springframework.shell.core.ShellRunner;
import org.springframework.shell.core.command.CommandParser;
import org.springframework.shell.core.command.CommandRegistry;

@Configuration
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.admin.cli", "com.bloxbean.cardano.yaci.store.dbutils",})
public class AdminCliConfig {

    @Bean
    public CommandParser commandParser(CommandRegistry commandRegistry) {
        return new AdminCliCommandParser(commandRegistry);
    }

    @Bean(name = "springShellApplicationRunner")
    public AdminCliShellRunner springShellApplicationRunner(ShellRunner shellRunner, CommandParser commandParser,
                                                            CommandRegistry commandRegistry) {
        var commandRunner = new NonInteractiveShellRunner(commandParser, commandRegistry);
        return new AdminCliShellRunner(shellRunner, args -> {
            // Spring Shell logs and discards parse errors for a command given on the command line.
            if (!args[0].startsWith("@")) {
                try {
                    commandParser.parse(String.join(" ", args));
                } catch (IllegalArgumentException e) {
                    ConsoleWriter.writeLn(ConsoleWriter.error(e.getMessage()));
                    throw new CommandFailedException(e.getMessage(), e, CommandFailedException.USAGE_EXIT_CODE);
                }
            }
            commandRunner.run(args);
        });
    }
}
