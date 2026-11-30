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
import static org.hamcrest.Matchers.is;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Whether something answers on a port, wherever on localhost it listens. */
class EmbeddedPortsTest {

    @Test
    void aListenerOnIpv4LoopbackAnswers() throws IOException {
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            assertThat(EmbeddedPorts.answers(listener.getLocalPort()), is(true));
        }
    }

    /** As GlassFish's listener bound to ::1, which the tests' URLs on localhost reach. */
    @Test
    void aListenerOnIpv6LoopbackOnlyAnswers() throws IOException {
        ServerSocket listener;
        try {
            listener = new ServerSocket(0, 50, InetAddress.getByName("::1"));
        } catch (IOException e) {
            Assumptions.abort("No IPv6 loopback here: " + e.getMessage());
            return;
        }
        try (listener) {
            Assumptions.assumeTrue(isLocalhost(InetAddress.getByName("::1")), "localhost doesn't resolve to ::1 here");
            assertThat(EmbeddedPorts.answers(listener.getLocalPort()), is(true));
        }
    }

    @Test
    void aClosedPortDoesntAnswer() throws IOException {
        int port;
        try (ServerSocket listener = new ServerSocket(0)) {
            port = listener.getLocalPort();
        }

        assertThat(EmbeddedPorts.answers(port), is(false));
    }

    private static boolean isLocalhost(InetAddress address) throws IOException {
        for (InetAddress localhost : InetAddress.getAllByName("localhost")) {
            if (localhost.equals(address)) {
                return true;
            }
        }
        return false;
    }
}
