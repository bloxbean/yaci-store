package com.bloxbean.cardano.yaci.store.admin.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.shell.core.ShellRunner;

import static org.mockito.Mockito.*;

class AdminCliShellRunnerTest {
    private final ShellRunner interactive = mock(ShellRunner.class);
    private final ShellRunner command = mock(ShellRunner.class);
    private final AdminCliShellRunner runner = new AdminCliShellRunner(interactive, command);

    @Test
    void runsTheCommandGivenOnTheCommandLine() throws Exception {
        String[] args = {"rollback-data", "--epoch", "450"};

        runner.run(new DefaultApplicationArguments(args));

        verify(command).run(args);
        verifyNoInteractions(interactive);
    }

    @Test
    void quotesArgumentsWithSpaces() throws Exception {
        runner.run(new DefaultApplicationArguments("rollback-data", "--rollback-files", "file:/my dir/r.yml"));

        verify(command).run(new String[]{"rollback-data", "--rollback-files", "\"file:/my dir/r.yml\""});
    }

    @ParameterizedTest
    @ValueSource(strings = {"--help", "-h"})
    void routesSubcommandHelpThroughTheBuiltInHelpCommand(String helpOption) throws Exception {
        runner.run(new DefaultApplicationArguments("snapshot", "sign", helpOption));

        verify(command).run(new String[]{"help", "snapshot", "sign"});
    }

    @Test
    void opensTheShellWithoutArguments() throws Exception {
        runner.run(new DefaultApplicationArguments());

        verify(interactive).run(new String[0]);
        verifyNoInteractions(command);
    }

    @Test
    void opensTheShellWithOnlySpringBootProperties() throws Exception {
        runner.run(new DefaultApplicationArguments("--spring.config.additional-location=file:/my dir/source.properties",
                "--spring.profiles.active=postgres"));

        verify(interactive).run(new String[0]);
        verifyNoInteractions(command);
    }

    @Test
    void leavesSpringBootPropertiesOutOfTheCommand() throws Exception {
        runner.run(new DefaultApplicationArguments("--spring.config.additional-location=file:/tmp/source.properties",
                "snapshot", "inspect", "--manifest=/tmp/m.json", "--store.cardano.protocol-magic=1"));

        verify(command).run(new String[]{"snapshot", "inspect", "--manifest=/tmp/m.json"});
        verifyNoInteractions(interactive);
    }

    @ParameterizedTest
    @ValueSource(strings = {"--help", "-h"})
    void routesTopLevelHelpThroughTheBuiltInHelpCommand(String helpOption) throws Exception {
        runner.run(new DefaultApplicationArguments(helpOption));

        verify(command).run(new String[]{"help"});
    }

    @Test
    void keepsAnEmptyOptionValue() throws Exception {
        runner.run(new DefaultApplicationArguments("snapshot", "export", "--spec-file", ""));

        verify(command).run(new String[]{"snapshot", "export", "--spec-file", "\"\""});
    }
}
