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
package ee.omnifish.arquillian.container.glassfish.pool;

import static ee.omnifish.arquillian.container.glassfish.pool.FakeGlassFish.freePort;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ee.omnifish.glassfish.admin.embedded.EmbeddedGlassFish;
import ee.omnifish.glassfish.admin.embedded.EmbeddedProcesses;

/** The GlassFish a test JVM hosts on a leased slot, with a stand-in for its JAR ({@link FakeEmbedded}). */
class HostedSlotTest {

    @TempDir
    Path tmp;

    private Path stage;
    private Path slotDir;
    private SlotLease lease;
    private EmbeddedGlassFish embedded;
    private PoolConfig config;

    @BeforeEach
    void leaseSlot() throws Exception {
        stage = Files.createDirectories(tmp.resolve("dist"));
        slotDir = Files.createDirectories(tmp.resolve("pool/slot-1"));
        SlotPorts ports = SlotPorts.embedded(freePort(), freePort(), 0, freePort(), freePort(), freePort(), freePort(),
                freePort());
        lease = new SlotLease(1, ports, PoolLocks.tryLock(slotDir.resolve("lock")), null, slotDir);
        config = new PoolConfig(tmp.resolve("pool"), null, 0, freePort(), PoolConfig.DEFAULT_PORT_STRIDE,
                SlotSetup.NONE, false, false, true);
        embedded = EmbeddedGlassFish.jar(stage, FakeEmbedded.jar(tmp.resolve("fake")), null, null);
    }

    @AfterEach
    void releaseSlot() {
        lease.close();
    }

    /**
     * What answered there after the start would be taken for GlassFish, so
     * the start fails before anything boots, and leaves nothing behind.
     */
    @Test
    void aStartFailsBeforeGlassFishBootsWhenSomethingAnswersOnTheSlotsPort() throws Exception {
        int http = lease.ports().httpPort();
        try (ServerSocket taken = new ServerSocket(http, 50, InetAddress.getLoopbackAddress())) {
            IOException failed = assertThrows(IOException.class, this::start);

            assertThat(failed.getMessage(), containsString("Something already answers on port " + http
                    + " of pool slot 1"));
            assertThat(EmbeddedProcesses.hosts(stage, slotDir), empty());
            try (Stream<Path> entries = Files.list(slotDir)) {
                assertThat(entries.filter(entry -> entry.getFileName().toString().startsWith("run-"))
                        .collect(Collectors.toList()), empty());
            }

            // Not refused as "hosts one already": the failed start let go of this JVM's slot.
            IOException again = assertThrows(IOException.class, this::start);
            assertThat(again.getMessage(), containsString("Something already answers on port " + http));
        }
    }

    /**
     * A linkage error while GlassFish boots, as a class path that mixes
     * versions gives, comes out as it is, and leaves nothing behind either.
     */
    @Test
    void aStartThatThrowsAnErrorLeavesNothingBehind() throws Exception {
        embedded = EmbeddedGlassFish.jar(stage, FakeEmbedded.failingJar(tmp.resolve("failing")), null, null);

        NoClassDefFoundError failed = assertThrows(NoClassDefFoundError.class, this::start);

        assertThat(failed.getMessage(), equalTo(FakeEmbedded.MISSING_CLASS));
        assertThat(EmbeddedProcesses.hosts(stage, slotDir), empty());
        try (Stream<Path> entries = Files.list(slotDir)) {
            assertThat(entries.filter(entry -> entry.getFileName().toString().startsWith("run-"))
                    .collect(Collectors.toList()), empty());
        }

        // Not refused as "hosts one already".
        assertThrows(NoClassDefFoundError.class, this::start);
    }

    private HostedSlot start() throws IOException {
        return HostedSlot.start(lease, embedded, config, new GlassFishPoolConfiguration());
    }
}
