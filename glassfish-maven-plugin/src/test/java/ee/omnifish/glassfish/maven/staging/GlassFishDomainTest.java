/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.maven.staging;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the fake asadmin is a shell script")
class GlassFishDomainTest {

    /** How long a stopped stand-in may take to end: one that's asked to end does at once. */
    private static final Duration EXIT_WAIT = Duration.ofSeconds(2);

    @TempDir
    Path home;

    @AfterEach
    void killServer() {
        FakeDomain.killServer(home);
    }

    @Test
    void aDomainRunsWhileItsPidFileNamesALiveProcess() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.START));
        assertThat(domain.isRunning(), is(false));

        domain.start(false, false, Duration.ofSeconds(30));

        assertThat(domain.isRunning(), is(true));
    }

    /** As after a server was killed: GlassFish only removes its pid file when it stops cleanly. */
    @Test
    void aStalePidFileDoesNotCount() throws Exception {
        FakeDomain.install(home, freePort(), "");
        Process ended = new ProcessBuilder("true").start();
        ended.waitFor();
        Files.writeString(home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("pid"), String.valueOf(ended.pid()));

        assertThat(new GlassFishDomain(home).isRunning(), is(false));
    }

    /** As after a server was killed, and the system gave its number to another process since. */
    @Test
    void aPidFileThatNamesAnotherProcessDoesNotCount() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.STOP));
        Files.writeString(home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("pid"),
                String.valueOf(ProcessHandle.current().pid()));

        assertThat(domain.isRunning(), is(false));
        assertThat(domain.stop(), is(false));
        assertThat(FakeDomain.calls(home), is(empty()));
    }

    /** Where the system doesn't say what a process runs, as on Windows: by when it started. */
    @Test
    void withoutItsCommandLineAProcessThatStartedAfterThePidFileWasWrittenIsAnothers() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), ""));
        Path pidFile = Files.writeString(home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("pid"), "1");
        Instant written = Files.getLastModifiedTime(pidFile).toInstant();

        assertThat(domain.isThisDomains(startedAt(written.minusSeconds(5)), Optional.empty(), pidFile), is(true));
        assertThat(domain.isThisDomains(startedAt(written.plusSeconds(5)), Optional.empty(), pidFile), is(false));
    }

    /**
     * Windows stamps a file by a coarser clock than a process's start, so a
     * {@code config/pid} written right after its server started can seem
     * older than that server.
     */
    @Test
    void withoutItsCommandLineAProcessThatSeemsToStartAClockTickAfterThePidFileIsTheDomains() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), ""));
        Path pidFile = Files.writeString(home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("pid"), "1");
        Instant written = Files.getLastModifiedTime(pidFile).toInstant();

        assertThat(domain.isThisDomains(startedAt(written.plusMillis(16)), Optional.empty(), pidFile), is(true));
    }

    /** A system property can set the admin port; GlassFish starts with it all the same. */
    @Test
    void theAdminPortMayComeFromASystemProperty() throws Exception {
        FakeDomain.install(home, 0, "");
        Path domainXml = home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("domain.xml");
        Files.writeString(domainXml, Files.readString(domainXml)
                .replace("port=\"0\"", "port=\"${ADMIN_PORT}\"")
                .replace("<domain>", "<domain><servers><server name=\"server\" config-ref=\"server-config\">"
                        + "<system-property name=\"ADMIN_PORT\" value=\"24848\"/></server></servers>"));

        assertThat(new GlassFishDomain(home).adminPort(), equalTo(24848));
    }

    /** Also when another server answers on its admin port: that's not this domain. */
    @Test
    void aDomainThatDoesNotRunIsLeftAlone() throws Exception {
        try (ServerSocket otherServer = new ServerSocket(0)) {
            GlassFishDomain domain = new GlassFishDomain(
                    FakeDomain.install(home, otherServer.getLocalPort(), FakeDomain.STOP));

            assertThat(domain.stop(), is(false));
            assertThat(FakeDomain.calls(home), is(empty()));
        }
    }

    @Test
    void stopDomainStopsIt() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(
                FakeDomain.install(home, freePort(), FakeDomain.START + FakeDomain.STOP));
        domain.start(false, false, Duration.ofSeconds(30));

        assertThat(domain.stop(), is(true));

        assertThat(domain.isRunning(), is(false));
        assertThat(FakeDomain.calls(home), equalTo(List.of("--terse start-domain --timeout 90 domain1",
                "--terse stop-domain domain1")));
    }

    /** As after mvnd's Ctrl+C during a post-start command, whose asadmin call keeps the interrupt. */
    @Test
    void anInterruptedThreadStillStopsTheDomainAndKeepsTheInterrupt() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(
                FakeDomain.install(home, freePort(), FakeDomain.START + FakeDomain.STOP));
        domain.start(false, false, Duration.ofSeconds(30));

        Thread.currentThread().interrupt();
        boolean stopped;
        boolean interruptedAfter;
        try {
            stopped = domain.stop();
        } finally {
            interruptedAfter = Thread.interrupted();
        }

        assertThat(stopped, is(true));
        assertThat(interruptedAfter, is(true));
        assertThat(domain.isRunning(), is(false));
    }

    /** As after mvn clean deleted the install it runs from: config/pid and asadmin are gone with it. */
    @Test
    void aDomainWhoseInstallIsGoneIsStoppedByItsCommandLine() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.START));
        domain.start(false, false, Duration.ofSeconds(30));
        ProcessHandle server = domain.process().orElseThrow();
        deleteInstall(home);

        assertThat(domain.process().map(ProcessHandle::pid), equalTo(Optional.of(server.pid())));
        assertThat(domain.stop(), is(true));
        assertThat(server.isAlive(), is(false));
    }

    /** As on GlassFish 7.0, which reads its timeout from AS_START_TIMEOUT instead, in milliseconds. */
    @Test
    void startDomainRunsWithoutTheTimeoutOptionWhereGlassFishDoesNotHaveIt() throws Exception {
        Path asadminTimeout = home.resolve("as-start-timeout.txt");
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(),
                "  *--timeout*) echo 'Invalid option: --timeout'; exit 1 ;;\n"
                + "  *start-domain*) echo \"$AS_START_TIMEOUT\" > '" + asadminTimeout + "' ;;\n"));

        domain.start(true, false, Duration.ofSeconds(30));

        assertThat(FakeDomain.calls(home), equalTo(List.of("--terse start-domain --timeout 90 --debug domain1",
                "--terse start-domain --debug domain1")));
        assertThat(Files.readString(asadminTimeout).trim(), equalTo("90000"));
    }

    /** Whichever distribution was unpacked there, also after mvn clean deleted it. */
    @Test
    void aServerOfAnyInstallInTheStageDirectoryIsFound() throws Exception {
        Path install = home.resolve("glassfish7");
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(install, freePort(), FakeDomain.START));
        domain.start(false, false, Duration.ofSeconds(30));
        try {
            deleteInstall(install);

            assertThat(GlassFishDomain.runningIn(home).map(GlassFishDomain::home), equalTo(Optional.of(install)));
            assertThat(GlassFishDomain.runningIn(home.resolve("glassfish7")), equalTo(Optional.empty()));
        } finally {
            domain.process().ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /**
     * Through its own handle, not with stop-domain --kill: when the domain
     * doesn't answer, GlassFish 7.1 kills the process config/pid.prev names
     * with it, whatever process that is by now.
     */
    @Test
    void aDomainThatKeepsRunningIsKilledThroughItsHandle() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.START
                + "  *--kill*) kill -9 $(cat \"$PID.prev\") ;;\n"), EXIT_WAIT);
        Process unrelated = FakeDomain.startIdle();
        try {
            Files.writeString(pidFile().resolveSibling("pid.prev"), String.valueOf(unrelated.pid()));
            domain.start(false, false, Duration.ofSeconds(30));
            ProcessHandle server = domain.process().orElseThrow();

            assertThat(domain.stop(), is(true));

            assertThat(server.isAlive(), is(false));
            assertThat(unrelated.isAlive(), is(true));
            assertThat(FakeDomain.calls(home), equalTo(List.of("--terse start-domain --timeout 90 domain1",
                    "--terse stop-domain domain1")));
        } finally {
            unrelated.destroyForcibly().waitFor();
        }
    }

    /** As when something keeps the domain running, and starts it again: the stop fails, and names that server. */
    @Test
    void aServerThatRunsAfterTheStopFailsIt() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(
                FakeDomain.install(home, freePort(), FakeDomain.START + FakeDomain.STOP_STARTS_ANOTHER), EXIT_WAIT);
        domain.start(false, false, Duration.ofSeconds(30));

        IOException e = assertThrows(IOException.class, domain::stop);

        assertThat(e.getMessage(), equalTo(GlassFishDomain.DOMAIN + " of " + home + " still runs, as process "
                + domain.process().orElseThrow().pid() + ", after it was stopped and killed"));
    }

    /**
     * As after mvn clean, with a server an interrupted build left waiting
     * for a debugger besides: both run this domain, so both end.
     */
    @Test
    void withoutAPidFileStopEndsEveryServerOfTheDomain() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.STOP),
                EXIT_WAIT);
        Process waiting = FakeDomain.startSuspendedServer(home);
        Process server = FakeDomain.startSuspendedServer(home);

        assertThat(domain.processes().size(), equalTo(2));
        assertThat(domain.stop(), is(true));

        assertThat(waiting.waitFor(5, TimeUnit.SECONDS), is(true));
        assertThat(server.waitFor(5, TimeUnit.SECONDS), is(true));
        assertThat(FakeDomain.calls(home), is(empty()));
    }

    /** As when a second start began while a server of the domain waited for a debugger. */
    @Test
    void stopAlsoEndsAServerOfTheDomainThatThePidFileDoesNotName() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(
                FakeDomain.install(home, freePort(), FakeDomain.START + FakeDomain.STOP), EXIT_WAIT);
        Process waiting = FakeDomain.startSuspendedServer(home);
        domain.start(false, false, Duration.ofSeconds(30));
        ProcessHandle server = domain.process().orElseThrow();

        assertThat(domain.stop(), is(true));

        assertThat(server.isAlive(), is(false));
        assertThat(waiting.waitFor(5, TimeUnit.SECONDS), is(true));
        assertThat(FakeDomain.calls(home), equalTo(List.of("--terse start-domain --timeout 90 domain1",
                "--terse stop-domain domain1")));
    }

    /** It names no process, so stop-domain can't stop one; the domain's servers are found by their arguments. */
    @Test
    void aMalformedPidFileIsPassedOver() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.STOP),
                EXIT_WAIT);
        Process waiting = FakeDomain.startSuspendedServer(home);
        Process server = FakeDomain.startSuspendedServer(home);
        Files.writeString(pidFile(), "not a pid");

        assertThat(domain.stop(), is(true));

        assertThat(waiting.waitFor(5, TimeUnit.SECONDS), is(true));
        assertThat(server.waitFor(5, TimeUnit.SECONDS), is(true));
        assertThat(FakeDomain.calls(home), is(empty()));
    }

    @Test
    void aPidFileThatNamesAnotherDomainsServerIsPassedOverAndThatServerLeftAlone() throws Exception {
        Process otherServer = FakeDomain.startServer(home.resolve("other"));
        try {
            GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.STOP),
                    EXIT_WAIT);
            Process waiting = FakeDomain.startSuspendedServer(home);
            Process server = FakeDomain.startSuspendedServer(home);
            Files.writeString(pidFile(), String.valueOf(otherServer.pid()));

            assertThat(domain.stop(), is(true));

            assertThat(waiting.waitFor(5, TimeUnit.SECONDS), is(true));
            assertThat(server.waitFor(5, TimeUnit.SECONDS), is(true));
            assertThat(otherServer.isAlive(), is(true));
            assertThat(FakeDomain.calls(home), is(empty()));
        } finally {
            otherServer.destroyForcibly().waitFor();
        }
    }

    @Test
    void aServerOfAnotherDomainIsLeftAlone() throws Exception {
        Process otherServer = FakeDomain.startSuspendedServer(home.resolve("other"));
        try {
            GlassFishDomain domain = new GlassFishDomain(
                    FakeDomain.install(home, freePort(), FakeDomain.START + FakeDomain.STOP));
            domain.start(false, false, Duration.ofSeconds(30));

            assertThat(domain.stop(), is(true));

            assertThat(domain.isRunning(), is(false));
            assertThat(otherServer.isAlive(), is(true));
        } finally {
            otherServer.destroyForcibly().waitFor();
        }
    }

    /** Where the system gives the arguments, they're compared whole. */
    @Test
    void anArgumentThatOnlyStartsWithTheDomainsDirectoryIsAnothers() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), FakeDomain.STOP));
        Process other = FakeDomain.startIdle("-Dcom.sun.aas.instanceRoot=" + domainDir() + " -Dother=1");
        try {
            assertThat(domain.processes(), is(empty()));
            assertThat(domain.stop(), is(false));
            assertThat(other.isAlive(), is(true));
        } finally {
            other.destroyForcibly().waitFor();
        }
    }

    /** Where the system gives only the command line, joined with spaces, the argument is looked for between spaces. */
    @Test
    void withOnlyItsCommandLineTheDomainsDirectoryIsLookedForBetweenSpaces() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), ""));
        String instanceRoot = "-Dcom.sun.aas.instanceRoot=" + domainDir();

        assertThat(domain.runsThisDomain(Optional.empty(), Optional.of("java " + instanceRoot + " Main")), is(true));
        assertThat(domain.runsThisDomain(Optional.empty(), Optional.of("java " + instanceRoot)), is(true));
        assertThat(domain.runsThisDomain(Optional.empty(), Optional.of("java " + instanceRoot + "0 Main")), is(false));
        assertThat(domain.runsThisDomain(Optional.empty(), Optional.of("java -Dx" + instanceRoot + " Main")),
                is(false));
    }

    /**
     * On Linux, Java gives no arguments for a command line longer than a
     * page, and only that page as its command line. A GlassFish server's is
     * longer, with the domain's directory past the first page when the
     * install's path is long; /proc has them all.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aServerWhoseDomainsDirectoryComesAfterTheFirstPageIsFound() throws Exception {
        GlassFishDomain domain = new GlassFishDomain(FakeDomain.install(home, freePort(), ""));
        List<String> args = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            args.add("-Dfiller" + i + "=" + "x".repeat(80));
        }
        args.add("-Dcom.sun.aas.instanceRoot=" + domainDir());
        Process server = FakeDomain.startIdle(args.toArray(String[]::new));
        try {
            Files.writeString(pidFile(), String.valueOf(server.pid()));
            assertThat(domain.process().map(ProcessHandle::pid), equalTo(Optional.of(server.pid())));

            Files.delete(pidFile());
            assertThat(domain.process().map(ProcessHandle::pid), equalTo(Optional.of(server.pid())));
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    void theDebugAddressComesFromTheDomain() throws Exception {
        assertThat(new GlassFishDomain(FakeDomain.install(home, freePort(), "")).debugAddress(), equalTo("9009"));
    }

    /** GlassFish moves these only on a restart, without reporting that; an HTTP listener moves at once. */
    @Test
    void aCommandThatMovesTheAdminJmxOrIiopListenerNeedsARestartGlassFishDoesNotReport() {
        String config = "set configs.config.server-config.";

        assertThat(GlassFishDomain.unreportedRestart(config + "network-config.network-listeners.network-listener"
                + ".admin-listener.port=4949", ""), equalTo("a set command changes the admin listener"));
        assertThat(GlassFishDomain.unreportedRestart(config + "admin-service.jmx-connector.system.port=8787", ""),
                containsString(" changes the JMX connector"));
        assertThat(GlassFishDomain.unreportedRestart(config + "iiop-service.iiop-listener.orb-listener-1.port=3800",
                ""), containsString(" changes an IIOP listener"));
        assertThat(GlassFishDomain.unreportedRestart(config + "network-config.network-listeners.network-listener"
                + ".http-listener-1.port=8282", ""), is(nullValue()));
        assertThat(GlassFishDomain.unreportedRestart("create-iiop-listener --iiopport 3900 orb-listener-2", ""),
                equalTo("a create-iiop-listener command changes an IIOP listener"));
        // After asadmin options, one with a value.
        assertThat(GlassFishDomain.unreportedRestart("--user admin " + config + "network-config.network-listeners"
                + ".network-listener.admin-listener.port=4949", ""),
                equalTo("a set command changes the admin listener"));
    }

    @Test
    void aCommandThatOnlyReadsNeedsNoRestart() {
        assertThat(GlassFishDomain.unreportedRestart("get configs.config.server-config.network-config"
                + ".network-listeners.network-listener.admin-listener.port", ""), is(nullValue()));
        assertThat(GlassFishDomain.unreportedRestart("list-iiop-listeners", ""), is(nullValue()));
        // A value that names it changes nothing about it.
        assertThat(GlassFishDomain.unreportedRestart("create-system-properties TEST_NOTE=admin-listener", ""),
                is(nullValue()));
    }

    /** GlassFish sets the property at once, but a JVM option that refers to it keeps the old value until a restart. */
    @Test
    void aSystemPropertyThatDomainXmlRefersToNeedsARestartGlassFishDoesNotReport() {
        String domainXml = "<jvm-options>-Dderived=${NAME}</jvm-options>"
                + "<jvm-options>-Ddotted=${my.prop}</jvm-options>";

        assertThat(GlassFishDomain.unreportedRestart("create-system-properties --target server A=1:NAME=x\\:y",
                domainXml), equalTo("a create-system-properties command changes NAME, which domain.xml refers to"));
        assertThat(GlassFishDomain.unreportedRestart("delete-system-property NAME", domainXml),
                containsString(" changes NAME"));
        // Read as it runs, with the --passwordfile moved in front.
        assertThat(GlassFishDomain.unreportedRestart("create-system-properties --target server-config NAME=27677"
                + " --passwordfile pw.txt", domainXml),
                equalTo("a create-system-properties command changes NAME, which domain.xml refers to"));
        assertThat(GlassFishDomain.unreportedRestart("create-system-properties OTHER=1", domainXml), is(nullValue()));
        // An escaped colon is part of the value.
        assertThat(GlassFishDomain.unreportedRestart("create-system-properties OTHER=a\\:NAME=b", domainXml),
                is(nullValue()));
        // The same change with set, where an escaped dot is part of the name.
        assertThat(GlassFishDomain.unreportedRestart("set server-config.system-property.NAME.value=27677", domainXml),
                equalTo("a set command changes NAME, which domain.xml refers to"));
        assertThat(GlassFishDomain.unreportedRestart(
                "set configs.config.server-config.system-property.my\\.prop.value=1", domainXml),
                equalTo("a set command changes my.prop, which domain.xml refers to"));
        assertThat(GlassFishDomain.unreportedRestart("set server-config.system-property.OTHER.value=1", domainXml),
                is(nullValue()));
    }


    /** A process of which the system only says when it started. */
    private static ProcessHandle.Info startedAt(Instant started) {
        return new ProcessHandle.Info() {
            @Override
            public Optional<String> command() {
                return Optional.empty();
            }

            @Override
            public Optional<String> commandLine() {
                return Optional.empty();
            }

            @Override
            public Optional<String[]> arguments() {
                return Optional.empty();
            }

            @Override
            public Optional<Instant> startInstant() {
                return Optional.of(started);
            }

            @Override
            public Optional<Duration> totalCpuDuration() {
                return Optional.empty();
            }

            @Override
            public Optional<String> user() {
                return Optional.empty();
            }
        };
    }

    private Path domainDir() {
        return home.resolve(GlassFishStaging.DOMAIN_CONFIG).getParent();
    }

    private Path pidFile() {
        return home.resolve(GlassFishStaging.DOMAIN_CONFIG).resolve("pid");
    }

    private static void deleteInstall(Path install) throws IOException {
        try (Stream<Path> files = Files.walk(install.resolve("glassfish"))) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
