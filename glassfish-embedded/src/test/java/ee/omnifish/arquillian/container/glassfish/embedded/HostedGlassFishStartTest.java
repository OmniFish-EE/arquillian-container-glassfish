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
package ee.omnifish.arquillian.container.glassfish.embedded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.glassfish.embeddable.GlassFish;
import org.glassfish.embeddable.GlassFishRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ee.omnifish.glassfish.admin.embedded.HostedGlassFish;

/**
 * {@link HostedGlassFish}'s start with a real GlassFish, from this module's
 * test class path: one whose listener doesn't open fails, as the pool's
 * slots and runs need, and the JVM boots GlassFish again after it.
 */
class HostedGlassFishStartTest {

    private static final Pattern HTTP_LISTENER = Pattern.compile("<network-listener\\b[^>]*\\bname=\"http-listener\"[^>]*>");

    /** An address no machine has (RFC 5737), where binding fails, as a port that's taken does. */
    private static final String UNBINDABLE = "192.0.2.1";

    private static final int HTTP_PORT = 7190;

    @TempDir
    Path tmp;

    /**
     * The start fails, and puts the JVM back, also where GlassFish logs the
     * listener's failure and says it started. The next one serves.
     */
    @Test
    void aStartWhoseListenerDoesntOpenFailsAndTheNextOneServes() throws Exception {
        HostedGlassFish.Settings unbindable = new HostedGlassFish.Settings()
                .configFile(unbindableDomainXml())
                .httpPort(HTTP_PORT)
                .awaitListeners(Duration.ofSeconds(2))
                .systemProperty("hosted.start.test", "set");

        IOException e = assertThrows(IOException.class, () -> HostedGlassFish.start(loader(), unbindable));

        // Where GlassFish says it started, the closed port; where it fails its start itself, that.
        assertTrue(e.getMessage().contains("HTTP port " + HTTP_PORT)
                || e.getMessage().startsWith("GlassFish Embedded didn't start"), e.getMessage());
        assertNull(System.getProperty("hosted.start.test"));

        HostedGlassFish.Settings settings = new HostedGlassFish.Settings()
                .httpPort(HTTP_PORT)
                .awaitListeners(Duration.ofSeconds(30));
        try (HostedGlassFish hosted = HostedGlassFish.start(loader(), settings)) {
            assertEquals(GlassFish.Status.STARTED, hosted.glassfish().getStatus());
            assertTrue(answers(HTTP_PORT));
        }
    }

    /** The test class path's GlassFish, as {@code GlassFishRuntime.bootstrap()} takes it. */
    private static ClassLoader loader() {
        return GlassFishRuntime.class.getClassLoader();
    }

    /** Embedded's own domain.xml, with its HTTP listener on {@link #UNBINDABLE}. */
    private Path unbindableDomainXml() throws IOException {
        String domainXml;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("org/glassfish/embed/domain.xml")) {
            domainXml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher listener = HTTP_LISTENER.matcher(domainXml);
        if (!listener.find()) {
            throw new IllegalStateException("Embedded's domain.xml has no http-listener");
        }
        String unbindable = listener.group()
                .replaceAll("\\s+address=\"[^\"]*\"", "")
                .replaceFirst("<network-listener", "<network-listener address=\"" + UNBINDABLE + "\"");
        return Files.writeString(tmp.resolve("domain.xml"), domainXml.substring(0, listener.start()) + unbindable
                + domainXml.substring(listener.end()));
    }

    private static boolean answers(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
