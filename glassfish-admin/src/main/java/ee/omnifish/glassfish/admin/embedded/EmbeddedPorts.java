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

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.List;

/**
 * The ports of a GlassFish Embedded child: HTTP, HTTPS, its debugger, and the
 * ports an application's remote EJBs and JMS open, its three IIOP listeners,
 * the JMS broker and the broker's RMI registry. {@link #standard()} leaves
 * those to Embedded's own {@code domain.xml}; a pool slot moves them, so the
 * children of several slots run side by side.
 */
public final class EmbeddedPorts {

    private final int http;
    private final int https;
    private final String debugAddress;
    private final int iiop;
    private final int iiopSsl;
    private final int iiopMutualAuth;
    private final int jms;
    private final int jmsRmi;

    private EmbeddedPorts(int http, int https, String debugAddress, int iiop, int iiopSsl, int iiopMutualAuth,
            int jms, int jmsRmi) {
        this.http = http;
        this.https = https;
        this.debugAddress = debugAddress;
        this.iiop = iiop;
        this.iiopSsl = iiopSsl;
        this.iiopMutualAuth = iiopMutualAuth;
        this.jms = jms;
        this.jmsRmi = jmsRmi;
    }

    /**
     * HTTP on 8080, HTTPS on 8181, the debugger on GlassFish's own port, on
     * localhost only, and the IIOP and JMS ports as Embedded's own
     * {@code domain.xml} has them.
     */
    public static EmbeddedPorts standard() {
        return new EmbeddedPorts(8080, 8181, "localhost:9009", 0, 0, 0, 0, 0);
    }

    /** All ports given, the debugger's on localhost. */
    public static EmbeddedPorts of(int http, int https, int debug, int iiop, int iiopSsl, int iiopMutualAuth,
            int jms, int jmsRmi) {
        return new EmbeddedPorts(http, https, "localhost:" + debug, iiop, iiopSsl, iiopMutualAuth, jms, jmsRmi);
    }

    public int http() {
        return http;
    }

    public int https() {
        return https;
    }

    /** Where a debugger attaches, as {@code host:port}. */
    public String debugAddress() {
        return debugAddress;
    }

    public int iiop() {
        return iiop;
    }

    public int iiopSsl() {
        return iiopSsl;
    }

    public int iiopMutualAuth() {
        return iiopMutualAuth;
    }

    public int jms() {
        return jms;
    }

    public int jmsRmi() {
        return jmsRmi;
    }

    /** Whether the IIOP and JMS ports are set, rather than left as Embedded's own {@code domain.xml} has them. */
    public boolean movesOthers() {
        return iiop != 0;
    }

    /**
     * Whether something accepts a TCP connection on {@code port} at any of
     * {@code localhost}'s addresses, as a listener bound to {@code ::1} only
     * does, which the tests' URLs, on {@code localhost}, reach too. The probe
     * itself doesn't count: on a free port in the ephemeral range, its own
     * socket can get that port, and connect to itself.
     */
    public static boolean answers(int port) {
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName("localhost");
        } catch (UnknownHostException e) {
            addresses = new InetAddress[] {InetAddress.getLoopbackAddress()};
        }
        for (InetAddress address : addresses) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), 1000);
                if (reachedListener(socket)) {
                    return true;
                }
            } catch (IOException e) {
                // Not at this address.
            }
        }
        return false;
    }

    /**
     * Whether {@code socket}, just connected, reached a listener, rather than
     * itself, as Linux and Windows let a socket do whose local port the OS
     * picked equal to the one it connects to. Such a socket is reset as it
     * closes: closed as usual, it would leave the port in {@code TIME_WAIT},
     * which on Linux keeps a listener from binding it. Package-private for
     * unit tests.
     */
    static boolean reachedListener(Socket socket) throws IOException {
        if (!socket.getLocalSocketAddress().equals(socket.getRemoteSocketAddress())) {
            return true;
        }

        socket.setSoLinger(true, 0);
        return false;
    }

    /** The ports a child opens when it starts: HTTP, and unless it runs the {@code jar}, HTTPS. */
    public List<Integer> listening(boolean jar) {
        return jar ? List.of(http) : List.of(http, https);
    }
}
