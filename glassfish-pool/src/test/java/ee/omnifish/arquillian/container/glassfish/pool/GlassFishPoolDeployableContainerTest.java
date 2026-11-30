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
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ee.omnifish.glassfish.admin.embedded.EmbeddedGlassFish;

/** The container itself, as Arquillian starts it, on a pool whose test JVMs host GlassFish. */
class GlassFishPoolDeployableContainerTest {

    @TempDir
    Path tmp;

    private Path pool;

    @BeforeEach
    void describeInProcessPool() throws Exception {
        pool = tmp.resolve("pool");
        Path stage = Files.createDirectories(tmp.resolve("dist"));
        EmbeddedPool.write(pool, EmbeddedGlassFish.jar(stage, FakeEmbedded.failingJar(tmp.resolve("failing")), null,
                null), "embedded", EmbeddedPool.IN_PROCESS);
        // Slot 1's HTTP port, the one the start checks, follows the admin base.
        System.setProperty(PoolConfig.SYS_ADMIN_BASE, String.valueOf(freePort() - 1));
    }

    @AfterEach
    void clearLayout() {
        System.clearProperty(PoolConfig.SYS_ADMIN_BASE);
    }

    /**
     * A linkage error while GlassFish boots comes out of start() as it is,
     * and the container releases its lease, so the next lease gets the
     * same slot rather than the pool growing.
     */
    @Test
    void aStartThatThrowsAnErrorReleasesTheSlot() throws Exception {
        GlassFishPoolConfiguration configuration = new GlassFishPoolConfiguration();
        configuration.setPoolDir(pool.toString());
        configuration.setLeaseTimeoutSeconds(10);
        GlassFishPoolDeployableContainer container = new GlassFishPoolDeployableContainer();
        container.setup(configuration);

        NoClassDefFoundError failed = assertThrows(NoClassDefFoundError.class, container::start);

        assertThat(failed.getMessage(), equalTo(FakeEmbedded.MISSING_CLASS));
        try (SlotLease lease = new SlotLeaser(PoolConfig.forTestJvm(pool), 10L).lease()) {
            assertThat(lease.slotIndex(), equalTo(1));
        }
    }
}
