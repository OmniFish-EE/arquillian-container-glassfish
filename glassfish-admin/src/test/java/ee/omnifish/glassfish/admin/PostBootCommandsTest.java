/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.admin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import ee.omnifish.glassfish.admin.PostBootCommands.CommandFailedException;

class PostBootCommandsTest {

    @Test
    void splitsCommandFromArguments() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.execute(
                List.of("--passwordfile /tmp/javajoe.pass create-file-user --groups Manager:Employee javajoe"),
                (command, args) -> captured.add(prepend(command, args)));

        assertEquals(1, captured.size());
        assertArrayEquals(
                new String[] { "--passwordfile", "/tmp/javajoe.pass", "create-file-user", "--groups", "Manager:Employee", "javajoe" },
                captured.get(0));
    }

    @Test
    void collapsesRepeatedWhitespace() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.execute(List.of("  create-file-user   --groups  Employee  bob  "),
                (command, args) -> captured.add(prepend(command, args)));

        assertArrayEquals(new String[] { "create-file-user", "--groups", "Employee", "bob" }, captured.get(0));
    }

    @Test
    void passesCommandWithoutArguments() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.execute(List.of("list-file-users"),
                (command, args) -> captured.add(prepend(command, args)));

        assertArrayEquals(new String[] { "list-file-users" }, captured.get(0));
    }

    @Test
    void warnsAndContinuesWhenACommandFails() {
        List<String> run = new ArrayList<>();
        PostBootCommands.execute(List.of("first", "boom", "third"), (command, args) -> {
            run.add(command);
            if ("boom".equals(command)) {
                throw new IllegalStateException("user already exists");
            }
        });

        assertEquals(List.of("first", "boom", "third"), run);
    }

    @Test
    void emptyListRunsNothing() {
        PostBootCommands.execute(List.of(), (command, args) -> {
            throw new AssertionError("should not be called");
        });
    }

    // --- run(), for the pool plugin's lists ---

    @Test
    void wordsGroupQuotedText() {
        assertEquals(List.of("create-file-user", "--groups", "Manager Employee", "joe"),
                PostBootCommands.words("create-file-user --groups \"Manager Employee\" joe"));
        assertEquals(List.of("set", "a=it's"), PostBootCommands.words("set \"a=it's\""));
        assertEquals(List.of("--property", "a=b c:d"), PostBootCommands.words("--property a='b c':d"));
        assertEquals(List.of("x", ""), PostBootCommands.words("x ''"));
        assertEquals(List.of(), PostBootCommands.words("   "));
    }

    /** asadmin reads backslash escapes such as {@code \:} itself. */
    @Test
    void wordsKeepBackslashes() {
        assertEquals(List.of("create-jvm-options", "-Dhosts=a\\:b", "\\\""),
                PostBootCommands.words("create-jvm-options -Dhosts=a\\:b '\\\"'"));
    }

    @Test
    void wordsRejectAnUnclosedQuote() {
        assertThrows(IllegalArgumentException.class, () -> PostBootCommands.words("set \"a=b"));
    }

    @Test
    void runPassesQuotedTextAsOneArgument() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.run(List.of("create-file-user --groups 'a b' joe"),
                (command, args) -> captured.add(prepend(command, args)), true);

        assertArrayEquals(new String[] { "create-file-user", "--groups", "a b", "joe" }, captured.get(0));
    }

    @Test
    void runStopsAtTheFirstFailureWhenToldTo() {
        List<String> run = new ArrayList<>();
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> PostBootCommands.run(List.of("first", "boom now", "third"), (command, args) -> {
                    run.add(command);
                    if ("boom".equals(command)) {
                        throw new IllegalStateException("user already exists");
                    }
                }, true));

        assertEquals(List.of("first", "boom"), run);
        assertTrue(e.getMessage().contains("boom now"), e.getMessage());
        assertTrue(e.getMessage().contains("user already exists"), e.getMessage());
    }

    /** A line that can't be read fails as a command, so the caller's policy covers it, as with any failure. */
    @Test
    void aLineThatCanNotBeReadFailsAsACommand() {
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> PostBootCommands.run(List.of("set \"a=b"), (command, args) -> {
                    throw new AssertionError("ran " + command);
                }, true));

        assertTrue(e.getMessage().contains("set \"a=b"), e.getMessage());

        List<String> run = new ArrayList<>();
        PostBootCommands.run(List.of("set \"a=b", "next"), (command, args) -> run.add(command), false);
        assertEquals(List.of("next"), run);
    }

    @Test
    void runContinuesAfterAFailureOtherwise() {
        List<String> run = new ArrayList<>();
        PostBootCommands.run(List.of("first", "boom", "third"), (command, args) -> {
            run.add(command);
            if ("boom".equals(command)) {
                throw new IllegalStateException("user already exists");
            }
        }, false);

        assertEquals(List.of("first", "boom", "third"), run);
    }

    // --- --passwordfile, which asadmin wants before the subcommand ---

    @Test
    void runMovesAPasswordFileAfterTheSubcommandInFront() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.run(List.of("create-file-user --groups student student --passwordfile /tmp/password.txt"),
                (command, args) -> captured.add(prepend(command, args)), true);

        assertArrayEquals(new String[] { "--passwordfile", "/tmp/password.txt", "create-file-user", "--groups",
                "student", "student" }, captured.get(0));
    }

    @Test
    void executeMovesAPasswordFileInFrontToo() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.execute(List.of("create-file-user --passwordfile=/tmp/password.txt --groups printer printer"),
                (command, args) -> captured.add(prepend(command, args)));

        assertArrayEquals(new String[] { "--passwordfile=/tmp/password.txt", "create-file-user", "--groups",
                "printer", "printer" }, captured.get(0));
    }

    @Test
    void aPasswordFileInFrontStaysThere() {
        List<String> words = List.of("--passwordfile", "/tmp/password.txt", "create-file-user", "alarm");

        assertEquals(words, PostBootCommands.passwordFileFirst(words));
    }

    /** For asadmin to report. */
    @Test
    void aPasswordFileWithoutAValueStaysWhereItIs() {
        List<String> words = List.of("create-file-user", "alarm", "--passwordfile");

        assertEquals(words, PostBootCommands.passwordFileFirst(words));
    }

    /** Rather than one of them quietly winning; it fails like any command. */
    @Test
    void twoPasswordFilesFailTheCommand() {
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> PostBootCommands.run(List.of("--passwordfile /a create-file-user --passwordfile=/b joe"),
                        (command, args) -> {
                            throw new AssertionError("ran " + command);
                        }, true));

        assertTrue(e.getMessage().contains("--passwordfile /a create-file-user --passwordfile=/b joe"),
                e.getMessage());
        assertTrue(e.getMessage().contains("More than one --passwordfile"), e.getMessage());
    }

    // --- In process, where GlassFish's own command runner wants the subcommand first ---

    /**
     * GlassFish looks up the first word as the subcommand, and reads the
     * passwords from a --passwordfile among the options; a line written for
     * asadmin works too.
     */
    @Test
    void runInProcessKeepsTheSubcommandFirst() {
        List<String[]> captured = new ArrayList<>();
        PostBootCommands.runInProcess(List.of(
                "create-file-user --groups student student --passwordfile /tmp/password.txt",
                "--passwordfile /tmp/password.txt create-file-user --groups printer printer",
                "--passwordfile=/tmp/password.txt create-file-user alarm",
                "create-system-properties a=b"),
                (command, args) -> captured.add(prepend(command, args)), true);

        assertArrayEquals(new String[] { "create-file-user", "--passwordfile", "/tmp/password.txt", "--groups",
                "student", "student" }, captured.get(0));
        assertArrayEquals(new String[] { "create-file-user", "--passwordfile", "/tmp/password.txt", "--groups",
                "printer", "printer" }, captured.get(1));
        assertArrayEquals(new String[] { "create-file-user", "--passwordfile=/tmp/password.txt", "alarm" },
                captured.get(2));
        assertArrayEquals(new String[] { "create-system-properties", "a=b" }, captured.get(3));
    }

    /** For GlassFish to report. */
    @Test
    void inProcessAPasswordFileWithoutAValueStaysWhereItIs() {
        List<String> words = List.of("create-file-user", "alarm", "--passwordfile");

        assertEquals(words, PostBootCommands.subcommandFirst(words));
    }

    @Test
    void inProcessTwoPasswordFilesFailTheCommandToo() {
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> PostBootCommands.runInProcess(List.of("create-file-user --passwordfile /a --passwordfile=/b joe"),
                        (command, args) -> {
                            throw new AssertionError("ran " + command);
                        }, true));

        assertTrue(e.getMessage().contains("More than one --passwordfile"), e.getMessage());
    }

    private static String[] prepend(String command, List<String> args) {
        List<String> all = new ArrayList<>();
        all.add(command);
        all.addAll(args);
        return all.toArray(String[]::new);
    }
}
