package com.bloxbean.cardano.yaci.store.admin.cli;

import org.junit.jupiter.api.Test;
import org.springframework.shell.core.command.Command;
import org.springframework.shell.core.command.CommandOption;
import org.springframework.shell.core.command.CommandRegistry;
import org.springframework.shell.core.command.ParsedInput;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminCliCommandParserTest {
    private final AdminCliCommandParser parser = new AdminCliCommandParser(new CommandRegistry(Set.of(
            Command.builder().name("rollback-data")
                    .options(CommandOption.with().longName("epoch").required(true).description("Epoch").type(Integer.class).build(),
                            CommandOption.with().longName("rollback-files").type(String.class).build())
                    .execute(ctx -> {}),
            Command.builder().name("snapshot verify")
                    .options(CommandOption.with().longName("manifest").required(true).description("Path to the manifest JSON")
                                    .type(String.class).build(),
                            CommandOption.with().shortName('l').longName("live").type(boolean.class).build())
                    .execute(ctx -> {}))));

    @Test
    void rejectsAnUnknownOptionNextToValidOnes() {
        assertThatThrownBy(() -> parser.parse("rollback-data --epoch 450 --rollback-file custom.yml"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unrecognised option '--rollback-file'");
        assertThatThrownBy(() -> parser.parse("snapshot verify --manifest /x --bogus y"))
                .hasMessage("Unrecognised option '--bogus'");
    }

    @Test
    void rejectsAMissingRequiredOption() {
        assertThatThrownBy(() -> parser.parse("snapshot verify --live"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing mandatory option '--manifest', Path to the manifest JSON");
    }

    @Test
    void acceptsDeclaredOptionsInEveryForm() {
        ParsedInput parsed = parser.parse("snapshot verify --manifest=/x -l");
        assertThat(parsed.options()).extracting(CommandOption::value).containsExactly("/x", "true");

        assertThat(parser.parse("snapshot verify --live false --manifest \"/my dir/m.json\"").options())
                .extracting(CommandOption::value).containsExactly("false", "/my dir/m.json");
        assertThat(parser.parse("rollback-data --epoch 450 --rollback-files file:/r.yml").options()).hasSize(2);
    }

    @Test
    void leavesHelpAndUnknownCommandsToSpringShell() {
        assertThat(parser.parse("rollback-data --help").options()).hasSize(1);
        assertThat(parser.parse("help snapshot verify").commandName()).isEqualTo("help");
        assertThat(parser.parse("no-such-command --x y").commandName()).isEqualTo("no-such-command");
    }
}
