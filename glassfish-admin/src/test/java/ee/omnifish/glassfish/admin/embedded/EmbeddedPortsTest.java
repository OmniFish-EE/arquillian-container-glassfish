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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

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

    /**
     * A probe whose own socket got the port it probes connects to itself, as
     * on Windows, which hands out ephemeral ports in turn. That's no listener,
     * and GlassFish can bind the port right afterwards.
     */
    @Test
    void aSocketConnectedToItselfIsNoListenerAndLeavesThePortFree() throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        int port;
        try (ServerSocket listener = new ServerSocket(0, 50, loopback)) {
            port = listener.getLocalPort();
        }

        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(loopback, port));
            try {
                socket.connect(new InetSocketAddress(loopback, port), 1000);
            } catch (IOException e) {
                Assumptions.abort("This OS doesn't let a socket connect to itself: " + e.getMessage());
            }

            assertThat(EmbeddedPorts.reachedListener(socket), is(false));
        }
        try (ServerSocket glassfish = new ServerSocket(port, 50, loopback)) {
            assertThat(glassfish.getLocalPort(), is(port));
        }
    }

    @Test
    void aListenerIsReached() throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 50, loopback);
             Socket socket = new Socket(loopback, listener.getLocalPort())) {
            assertThat(EmbeddedPorts.reachedListener(socket), is(true));
        }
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
