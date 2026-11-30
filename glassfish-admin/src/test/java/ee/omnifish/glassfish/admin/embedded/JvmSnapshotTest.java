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
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

import java.io.InputStream;
import java.security.Provider;
import java.security.Security;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

import org.junit.jupiter.api.Test;

/** What GlassFish leaves changed in the JVM that hosted it, put back. */
class JvmSnapshotTest {

    private static final ClassLoader HOST = JvmSnapshotTest.class.getClassLoader();

    @Test
    void theSystemPropertiesAreRestored() {
        System.setProperty("jvm.snapshot.changed", "before");
        System.setProperty("jvm.snapshot.removed", "before");
        try {
            JvmSnapshot snapshot = JvmSnapshot.take();
            System.setProperty("jvm.snapshot.changed", "by GlassFish");
            System.clearProperty("jvm.snapshot.removed");
            System.setProperty("jvm.snapshot.added", "by GlassFish");

            snapshot.restore(HOST);

            assertThat(System.getProperty("jvm.snapshot.changed"), equalTo("before"));
            assertThat(System.getProperty("jvm.snapshot.removed"), equalTo("before"));
            assertThat(System.getProperty("jvm.snapshot.added"), nullValue());
        } finally {
            System.clearProperty("jvm.snapshot.changed");
            System.clearProperty("jvm.snapshot.removed");
            System.clearProperty("jvm.snapshot.added");
        }
    }

    /** GlassFish replaces them with its own, which may trust nothing, and Maven's HTTPS uses them after a run. */
    @Test
    void theTlsDefaultsAreRestored() throws Exception {
        SSLContext context = SSLContext.getDefault();
        SSLSocketFactory factory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HostnameVerifier verifier = HttpsURLConnection.getDefaultHostnameVerifier();
        JvmSnapshot snapshot = JvmSnapshot.take();
        SSLContext glassfishs = SSLContext.getInstance("TLS");
        glassfishs.init(null, null, null);
        SSLContext.setDefault(glassfishs);
        HttpsURLConnection.setDefaultSSLSocketFactory(glassfishs.getSocketFactory());
        HttpsURLConnection.setDefaultHostnameVerifier((host, session) -> true);

        snapshot.restore(HOST);

        assertThat(SSLContext.getDefault(), sameInstance(context));
        assertThat(HttpsURLConnection.getDefaultSSLSocketFactory(), sameInstance(factory));
        assertThat(HttpsURLConnection.getDefaultHostnameVerifier(), sameInstance(verifier));
    }

    /**
     * GlassFish adds one of its own, from a class loader that's closed after
     * its stop; one the host adds meanwhile stays.
     */
    @Test
    void glassFishsSecurityProviderIsRemovedAndTheHostsStays() throws Exception {
        GlassFishLoader glassfish = new GlassFishLoader();
        try {
            JvmSnapshot snapshot = JvmSnapshot.take();
            Security.addProvider(glassfish.provider());
            Security.addProvider(new Provider("JvmSnapshotTestHost", "1", "added by the host meanwhile") { });

            snapshot.restore(glassfish);

            assertThat(Security.getProvider(GlassFishsProvider.NAME), nullValue());
            assertThat(Security.getProvider("JvmSnapshotTestHost"), notNullValue());
        } finally {
            Security.removeProvider(GlassFishsProvider.NAME);
            Security.removeProvider("JvmSnapshotTestHost");
        }
    }

    /** A GlassFish that shares the host's class loader can't be told apart from it. */
    @Test
    void noSecurityProviderIsRemovedForAGlassFishOfTheHostsClassLoader() {
        try {
            JvmSnapshot snapshot = JvmSnapshot.take();
            Security.addProvider(new GlassFishsProvider());

            snapshot.restore(HOST);

            assertThat(Security.getProvider(GlassFishsProvider.NAME), notNullValue());
        } finally {
            Security.removeProvider(GlassFishsProvider.NAME);
        }
    }

    /** Stands in for GlassFish's own provider. */
    public static final class GlassFishsProvider extends Provider {

        static final String NAME = "JvmSnapshotTestGlassFish";

        private static final long serialVersionUID = 1L;

        public GlassFishsProvider() {
            super(NAME, "1", "added by GlassFish");
        }
    }

    /** Defines {@link GlassFishsProvider} anew, as GlassFish's class loader defines its own classes. */
    private static final class GlassFishLoader extends ClassLoader {

        GlassFishLoader() {
            super(HOST);
        }

        Provider provider() throws Exception {
            String name = GlassFishsProvider.class.getName();
            byte[] bytes;
            try (InputStream in = HOST.getResourceAsStream(name.replace('.', '/') + ".class")) {
                bytes = in.readAllBytes();
            }
            Class<?> type = defineClass(name, bytes, 0, bytes.length);
            return (Provider) type.getDeclaredConstructor().newInstance();
        }
    }
}
