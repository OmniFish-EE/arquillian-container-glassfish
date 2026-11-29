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
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import org.glassfish.embeddable.BootstrapProperties;
import org.glassfish.embeddable.GlassFish;
import org.glassfish.embeddable.GlassFishRuntime;
import org.glassfish.embeddable.spi.RuntimeBuilder;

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
        Path services = Files.createDirectories(tmp.resolve("META-INF/services"));
        Files.writeString(services.resolve(RuntimeBuilder.class.getName()), FailingBuilder.class.getName());
        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .systemProperty("hosted.glassfish.test", "set");
        ClassLoader caller = Thread.currentThread().getContextClassLoader();

        try (URLClassLoader loader = new URLClassLoader(new URL[] {tmp.toUri().toURL()}, getClass().getClassLoader())) {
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
}
