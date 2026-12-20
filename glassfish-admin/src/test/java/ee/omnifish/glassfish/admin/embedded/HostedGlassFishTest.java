/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 *
 * The contents of this file are subject to the terms of either the GNU
 * General Public License Version 2 only ("GPL") or the Common Development
 * and Distribution License("CDDL") (collectively, the "License").  You
 * may not use this file except in compliance with the License.  You can
 * obtain a copy of the License at
 * https://github.com/payara/Payara/blob/master/LICENSE.txt
 */
package ee.omnifish.glassfish.admin.embedded;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;

import org.glassfish.embeddable.BootstrapProperties;
import org.glassfish.embeddable.CommandRunner;
import org.glassfish.embeddable.Deployer;
import org.glassfish.embeddable.GlassFish;
import org.glassfish.embeddable.GlassFishException;
import org.glassfish.embeddable.GlassFishProperties;
import org.glassfish.embeddable.GlassFishRuntime;
import org.glassfish.embeddable.spi.RuntimeBuilder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link HostedGlassFish} without GlassFish: this module's tests have its API,
 * but no runtime. The {@code glassfish-embedded} Arquillian Container's tests
 * boot a real one through it.
 */
class HostedGlassFishTest {

    @TempDir
    Path tmp;

    @AfterEach
    void resetFakeRuntime() {
        FakeRuntimeBuilder.startError = null;
        FakeRuntimeBuilder.shutdownError = null;
    }

    @Test
    void aGlassFishThatDoesntStartLeavesTheJvmAsItWas() {
        String trustStore = System.getProperty("javax.net.ssl.trustStore");
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .systemProperty("hosted.glassfish.test", "set")
                .trustStore(tmp.resolve("cacerts.p12"), "changeit");

        IOException e = assertThrows(IOException.class,
                () -> HostedGlassFish.start(getClass().getClassLoader(), settings));

        assertThat(e.getMessage(), startsWith("GlassFish Embedded didn't start"));
        assertThat(System.getProperty("hosted.glassfish.test"), nullValue());
        assertThat(System.getProperty("javax.net.ssl.trustStore"), equalTo(trustStore));
    }

    /** GlassFish's own login.conf would be empty, so it gets its domain directory's. */
    @Test
    void glassFishLogsInWithItsDomainDirectorysLoginConf() throws IOException {
        try (EmbeddedWorkDir workDir = hostWorkDir()) {
            HostedGlassFish.Settings settings = HostedGlassFish.Settings.of(glassfish(), workDir,
                    EmbeddedPorts.standard());

            assertThat(settings.systemProperties(), hasEntry(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY,
                    workDir.loginConf().toAbsolutePath().toString()));
        }
    }

    /** A login configuration of the user's own, a system property set later, replaces it. */
    @Test
    void aLoginConfOfTheUsersOwnReplacesIt() throws IOException {
        try (EmbeddedWorkDir workDir = hostWorkDir()) {
            HostedGlassFish.Settings settings = HostedGlassFish.Settings.of(glassfish(), workDir,
                    EmbeddedPorts.standard())
                    .systemProperties(List.of(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY + "=/my/login.conf"));

            assertThat(settings.systemProperties(), hasEntry(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY, "/my/login.conf"));
        }
    }

    /** As does one the JVM has, which the settings then leave as it is. */
    @Test
    void theJvmsLoginConfIsKept() throws IOException {
        System.setProperty(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY, "/jvm/login.conf");
        try (EmbeddedWorkDir workDir = hostWorkDir()) {
            HostedGlassFish.Settings settings = HostedGlassFish.Settings.of(glassfish(), workDir,
                    EmbeddedPorts.standard());

            assertThat(settings.systemProperties(), not(hasKey(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY)));
        } finally {
            System.clearProperty(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY);
        }
    }

    /** One that didn't start doesn't count as the one the JVM hosts. */
    @Test
    void aGlassFishThatDidntStartCanBeTriedAgain() {
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings();
        assertThrows(IOException.class, () -> HostedGlassFish.start(getClass().getClassLoader(), settings));

        IOException e = assertThrows(IOException.class,
                () -> HostedGlassFish.start(getClass().getClassLoader(), settings));

        assertThat(e.getMessage(), startsWith("GlassFish Embedded didn't start"));
    }

    /**
     * A linkage error while GlassFish boots, as a class path that mixes two
     * versions gives, still leaves the JVM as it was, and comes out as it is.
     */
    @Test
    void aGlassFishThatThrowsAnErrorLeavesTheJvmAsItWas() throws Exception {
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .systemProperty("hosted.glassfish.test", "set");
        ClassLoader caller = Thread.currentThread().getContextClassLoader();

        try (URLClassLoader loader = loaderWith(FailingBuilder.class)) {
            NoClassDefFoundError e = assertThrows(NoClassDefFoundError.class,
                    () -> HostedGlassFish.start(loader, settings));

            assertThat(e.getMessage(), equalTo(FailingBuilder.MESSAGE));
            assertThat(System.getProperty("hosted.glassfish.test"), nullValue());
            assertThat(Thread.currentThread().getContextClassLoader(), sameInstance(caller));
            assertThrows(NoClassDefFoundError.class, () -> HostedGlassFish.start(loader, settings));
        }
    }

    /** Stands in for GlassFish's runtime, failing as a GlassFish that misses one of its classes does. */
    public static final class FailingBuilder implements RuntimeBuilder {

        static final String MESSAGE = "org/glassfish/grizzly/threadpool/ThreadPoolInfo";

        @Override
        public GlassFishRuntime build(BootstrapProperties properties, ClassLoader classLoader) {
            throw new NoClassDefFoundError(MESSAGE);
        }

        @Override
        public boolean handles(BootstrapProperties properties) {
            return true;
        }
    }

    /**
     * GlassFish shares its embeddable API with the host, which calls it, and
     * nothing else: the host's copy of a subpackage's type, such as
     * web-embed-api's Context, which extends GlassFish's ServletContext,
     * would clash with GlassFish's own.
     */
    @Test
    void glassFishSharesOnlyItsEmbeddableApiWithTheHost() throws Exception {
        Class<?> hostsContext = Class.forName("org.glassfish.embeddable.web.Context");
        List<Path> classPath = List.of(jarOf(hostsContext), jarOf(Class.forName("jakarta.servlet.ServletContext")));

        try (URLClassLoader glassfish = HostedGlassFish.classLoader(classPath)) {
            assertThat(glassfish.loadClass(GlassFishRuntime.class.getName()), sameInstance(GlassFishRuntime.class));
            assertThat(glassfish.loadClass(GlassFish.Status.class.getName()), sameInstance(GlassFish.Status.class));
            assertThat(glassfish.loadClass(RuntimeBuilder.class.getName()), sameInstance(RuntimeBuilder.class));

            Class<?> context = glassfish.loadClass(hostsContext.getName());
            assertThat(context, not(sameInstance(hostsContext)));
            assertThat(context.getClassLoader(), sameInstance(glassfish));
        }
    }

    private static Path jarOf(Class<?> type) throws Exception {
        return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /**
     * A GlassFish that says it started, but doesn't listen, as GlassFish 7.1
     * and 8.0 do when a listener fails: the start fails, naming the port.
     */
    @Test
    void aGlassFishThatSaysItStartedButDoesntListenFails() throws Exception {
        int port = closedPort();
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .httpPort(port)
                .awaitListeners(Duration.ofSeconds(1))
                .systemProperty("hosted.glassfish.test", "set");

        try (URLClassLoader loader = loaderWith(FakeRuntimeBuilder.class)) {
            IOException e = assertThrows(IOException.class, () -> HostedGlassFish.start(loader, settings));

            assertThat(e.getMessage(), startsWith("GlassFish Embedded says it started, but nothing accepts "
                    + "connections on its HTTP port " + port + " after 1 seconds."));
            assertThat(System.getProperty("hosted.glassfish.test"), nullValue());
        }
    }

    /**
     * When shutting down what started fails too, the start's own failure is
     * what comes out, with the other suppressed, and the JVM is still
     * restored.
     */
    @Test
    void aFailingShutdownLeavesTheStartsFailureAndTheJvmRestored() throws Exception {
        NoClassDefFoundError startError = new NoClassDefFoundError("at the start");
        NoClassDefFoundError shutdownError = new NoClassDefFoundError("at the shutdown");
        FakeRuntimeBuilder.startError = startError;
        FakeRuntimeBuilder.shutdownError = shutdownError;
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .systemProperty("hosted.glassfish.test", "set");
        ClassLoader caller = Thread.currentThread().getContextClassLoader();

        try (URLClassLoader loader = loaderWith(FakeRuntimeBuilder.class)) {
            NoClassDefFoundError e = assertThrows(NoClassDefFoundError.class,
                    () -> HostedGlassFish.start(loader, settings));

            assertThat(e, sameInstance(startError));
            assertThat(e.getSuppressed(), arrayContaining(shutdownError));
            assertThat(System.getProperty("hosted.glassfish.test"), nullValue());
            assertThat(Thread.currentThread().getContextClassLoader(), sameInstance(caller));
        }
    }

    /** A class loader that finds {@code builder} as GlassFish's runtime. */
    private URLClassLoader loaderWith(Class<? extends RuntimeBuilder> builder) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve(builder.getSimpleName()));
        Path services = Files.createDirectories(dir.resolve("META-INF/services"));
        Files.writeString(services.resolve(RuntimeBuilder.class.getName()), builder.getName());
        return new URLClassLoader(new URL[] {dir.toUri().toURL()}, getClass().getClassLoader());
    }

    private EmbeddedGlassFish glassfish() throws IOException {
        Path jar = tmp.resolve("glassfish-embedded-all-8.0.5.jar");
        if (!Files.exists(jar)) {
            EmbeddedWorkDirTest.jar(jar, "<domain embedded=\"true\"/>");
        }
        return EmbeddedGlassFish.jar(tmp, jar, null, null);
    }

    private EmbeddedWorkDir hostWorkDir() throws IOException {
        return EmbeddedWorkDir.forHost(tmp.resolve("work"), glassfish(), EmbeddedPorts.standard(), null, null);
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A GlassFish runtime that starts without listening, or fails as it's told. */
    public static final class FakeRuntimeBuilder implements RuntimeBuilder {

        static volatile Error startError;
        static volatile Error shutdownError;

        @Override
        public GlassFishRuntime build(BootstrapProperties properties, ClassLoader classLoader) {
            return new FakeRuntime();
        }

        @Override
        public boolean handles(BootstrapProperties properties) {
            return true;
        }
    }

    private static final class FakeRuntime extends GlassFishRuntime {

        @Override
        public GlassFish newGlassFish(GlassFishProperties properties) {
            return new FakeGlassFish();
        }

        @Override
        public void shutdown() throws GlassFishException {
            shutdownInternal();
            if (FakeRuntimeBuilder.shutdownError != null) {
                throw FakeRuntimeBuilder.shutdownError;
            }
        }
    }

    private static final class FakeGlassFish implements GlassFish {

        private Status status = Status.INIT;

        @Override
        public void start() {
            if (FakeRuntimeBuilder.startError != null) {
                throw FakeRuntimeBuilder.startError;
            }
            status = Status.STARTED;
        }

        @Override
        public void stop() {
            status = Status.STOPPED;
        }

        @Override
        public void dispose() {
            status = Status.DISPOSED;
        }

        @Override
        public Status getStatus() {
            return status;
        }

        @Override
        public <T> T getService(Class<T> serviceType) {
            return null;
        }

        @Override
        public <T> T getService(Class<T> serviceType, String serviceName) {
            return null;
        }

        @Override
        public Deployer getDeployer() {
            return null;
        }

        @Override
        public CommandRunner getCommandRunner() {
            return null;
        }
    }
}
