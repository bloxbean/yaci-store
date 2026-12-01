package com.bloxbean.cardano.yaci.store.admin.cli;

import org.springframework.shell.core.command.Command;
import org.springframework.shell.core.command.CommandOption;
import org.springframework.shell.core.command.CommandParser;
import org.springframework.shell.core.command.CommandRegistry;
import org.springframework.shell.core.command.DefaultCommandParser;
import org.springframework.shell.core.command.ParsedInput;

import java.util.List;

/**
 * Rejects options the command does not declare and missing required options, as Spring Shell 3 did. Spring Shell 4
 * ignores unknown options, so a typo ({@code rollback-data --epoch 450 --rollback-file x.yml}) would run the command
 * with its defaults. Used by both the interactive shell and a command given on the command line.
 */
public class AdminCliCommandParser implements CommandParser {
    private final CommandParser delegate;
    private final CommandRegistry commandRegistry;

    public AdminCliCommandParser(CommandRegistry commandRegistry) {
        this.delegate = new DefaultCommandParser(commandRegistry);
        this.commandRegistry = commandRegistry;
    }

    @Override
    public ParsedInput parse(String input) {
        ParsedInput parsedInput = delegate.parse(input);
        String commandName = parsedInput.subCommands().isEmpty() ? parsedInput.commandName()
                : parsedInput.commandName() + " " + String.join(" ", parsedInput.subCommands());
        Command command = commandRegistry.getCommandByName(commandName);
        if (command == null) // unknown command: Spring Shell reports it
            return parsedInput;

        List<CommandOption> declared = command.getOptions();
        for (CommandOption option : parsedInput.options()) {
            if (!isHelp(option) && declared.stream().noneMatch(d -> matches(d, option)))
                throw new IllegalArgumentException("Unrecognised option '" + name(option) + "'");
        }
        if (parsedInput.options().stream().anyMatch(AdminCliCommandParser::isHelp))
            return parsedInput;
        for (CommandOption option : declared) {
            if (Boolean.TRUE.equals(option.required()) && parsedInput.options().stream().noneMatch(o -> matches(option, o)))
                throw new IllegalArgumentException("Missing mandatory option '--" + option.longName() + "', "
                        + option.description());
        }
        return parsedInput;
    }

    private static boolean matches(CommandOption declared, CommandOption given) {
        return given.longName().isEmpty() ? declared.isOptionEqual("-" + given.shortName())
                : declared.isOptionEqual("--" + given.longName());
    }

    private static boolean isHelp(CommandOption option) {
        return "help".equals(option.longName()) || option.shortName() == 'h';
    }

    private static String name(CommandOption option) {
        return option.longName().isEmpty() ? "-" + option.shortName() : "--" + option.longName();
    }
}
