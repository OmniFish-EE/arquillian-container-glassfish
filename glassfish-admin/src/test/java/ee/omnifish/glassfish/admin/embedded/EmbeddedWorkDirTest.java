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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.URIParameter;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.Configuration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EmbeddedWorkDirTest {

    private static final EmbeddedPorts STANDARD = EmbeddedPorts.standard();

    /** Slot 1 of a pool with the default ports. */
    private static final EmbeddedPorts SLOT = EmbeddedPorts.of(14849, 14850, 14857, 14851, 14852, 14853, 14854,
            14855);

    /** The part of Embedded's own domain.xml that has the IIOP and JMS ports. */
    private static final String DOMAIN_XML = "<domain><servers><server name=\"server\" config-ref=\"server-config\"/>"
            + "</servers><configs><config name=\"server-config\"><iiop-service>"
            + "<iiop-listener address=\"0.0.0.0\" id=\"orb-listener-1\" port=\"3700\"/>"
            + "<iiop-listener security-enabled=\"true\" address=\"0.0.0.0\" id=\"SSL\" port=\"3820\"/>"
            + "<iiop-listener security-enabled=\"true\" address=\"0.0.0.0\" id=\"SSL_MUTUALAUTH\" port=\"3920\"/>"
            + "</iiop-service><jms-service type=\"EMBEDDED\" default-jms-host=\"default_JMS_host\">"
            + "<jms-host name=\"default_JMS_host\" port=\"7676\"/></jms-service></config></configs></domain>";

    /** Stands in for the pid of the Maven that runs the child. */
    private static final long OWNER = Long.MAX_VALUE;

    @TempDir
    Path tmp;

    @Test
    void theJarsChildGetsACopyOfTheArchive() throws IOException {
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive, jar(),
                STANDARD)) {
            assertThat(workDir.dir(), equalTo(tmp.resolve("work/run-" + OWNER)));
            assertThat(workDir.archiveName(), equalTo("shop.war"));
            assertThat(names(workDir.dir()), containsInAnyOrder("shop.war", EmbeddedWorkDir.DOMAIN_DIR));
            assertThat(Files.readString(workDir.dir().resolve("shop.war")), equalTo("war"));
        }
    }

    /**
     * The JAR runs on a domain directory of its own also on the standard
     * ports, from its own domain.xml, with an empty keyfile, which the file
     * realm needs for create-file-user, and a login.conf, which a login to it
     * needs.
     */
    @Test
    void theJarsChildGetsADomainDirectoryWithAKeyfileAndALoginConf() throws Exception {
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive, jar(),
                STANDARD)) {
            Path config = workDir.domainDir().resolve("config");
            assertThat(Files.readString(config.resolve("domain.xml")), equalTo("<domain embedded=\"true\"/>"));
            assertThat(Files.size(config.resolve("keyfile")), equalTo(0L));
            assertThat(workDir.loginConf(), equalTo(config.resolve("login.conf")));
            assertThat(loginModules(workDir.loginConf(), "fileRealm"),
                    contains("com.sun.enterprise.security.auth.login.FileLoginModule"));
        }
    }

    /** The login.conf of GlassFish's domain template, which JAAS reads, with a login module for each realm. */
    @Test
    void theTemplatesLoginConfHasTheRealmsOfGlassFish() throws Exception {
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive, jar(),
                STANDARD)) {
            assertThat(loginModules(workDir.loginConf(), "ldapRealm"),
                    contains("com.sun.enterprise.security.auth.login.LDAPLoginModule"));
            assertThat(loginModules(workDir.loginConf(), "jdbcRealm"),
                    contains("com.sun.enterprise.security.ee.authentication.glassfish.jdbc.JDBCLoginModule"));
            assertThat(loginModules(workDir.loginConf(), "digestRealm"),
                    contains("com.sun.enterprise.security.ee.authentication.glassfish.digest.DigestLoginModule"));
            assertThat(loginModules(workDir.loginConf(), "pamRealm"),
                    contains("com.sun.enterprise.security.ee.authentication.glassfish.pam.PamLoginModule"));
        }
    }

    /** An install's static shell gets domain1's login.conf, which suits its version. */
    @Test
    void anInstallsChildGetsDomain1sLoginConf() throws Exception {
        Path home = install(tmp.resolve("glassfish8"), "<domain embedded=\"true\"/>");
        Files.writeString(home.resolve(EmbeddedGlassFish.DOMAIN_CONFIG).resolve("login.conf"), "logins of domain1");
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive,
                EmbeddedGlassFish.install(tmp, home, trustStore(tmp.resolve("custom.p12"), "secret"), "secret"),
                STANDARD)) {
            assertThat(Files.readString(workDir.loginConf()), equalTo("logins of domain1"));
        }
    }

    /** GlassFish opens its truststore with its master password, so the child gets a copy that has it. */
    @Test
    void theJarsChildGetsACopyOfItsTruststore() throws Exception {
        Path trustStore = trustStore(tmp.resolve("custom.p12"), "secret");
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive,
                EmbeddedGlassFish.jar(tmp, jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), DOMAIN_XML),
                        trustStore, "secret"), STANDARD)) {
            assertThat(names(workDir.dir()), containsInAnyOrder("shop.war", EmbeddedWorkDir.TRUST_STORE,
                    EmbeddedWorkDir.DOMAIN_DIR));
            assertThat(load(workDir.dir().resolve(EmbeddedWorkDir.TRUST_STORE), "changeit").getCertificate("idp"),
                    equalTo(certificate()));
        }
    }

    @Test
    void anInstallsChildGetsADomainDirectory() throws Exception {
        Path home = install(tmp.resolve("glassfish8"), "<domain embedded=\"true\"/>");
        Path trustStore = trustStore(tmp.resolve("custom.p12"), "secret");
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive,
                EmbeddedGlassFish.install(tmp, home, trustStore, "secret"), STANDARD)) {
            Path domain = workDir.dir().resolve(EmbeddedWorkDir.DOMAIN_DIR);
            assertThat(names(domain.resolve("config")), containsInAnyOrder("domain.xml", "keyfile",
                    "login.conf", "keystore.p12", "cacerts.p12"));
            assertThat(loginModules(domain.resolve("config/login.conf"), "fileRealm"),
                    contains("com.sun.enterprise.security.auth.login.FileLoginModule"));
            assertThat(Files.size(domain.resolve("config/keyfile")), equalTo(0L));
            assertThat(Files.readString(domain.resolve("config/domain.xml")), equalTo("<domain embedded=\"true\"/>"));
            assertThat(Files.readString(domain.resolve("config/keystore.p12")), equalTo("key of s1as"));
            assertThat(load(domain.resolve("config/cacerts.p12"), "changeit").getCertificate("idp"),
                    equalTo(certificate()));
            assertThat(Files.isDirectory(domain.resolve("docroot")), is(true));
        }
    }

    @Test
    void aStaticShellWithoutEmbeddedsDomainCantRun() throws IOException {
        Path home = install(tmp.resolve("glassfish7"), null);
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        IOException e = assertThrows(IOException.class, () -> EmbeddedWorkDir.create(tmp.resolve("work"), OWNER,
                archive, EmbeddedGlassFish.install(tmp, home, home.resolve("unused.p12"), "changeit"), STANDARD));

        assertThat(e.getMessage(), containsString("has no org/glassfish/embed/domain.xml"));
    }

    /** GlassFish's deploy command splits a file name where it has a space. */
    @Test
    void anArchiveNameWithASpaceCantBeDeployed() throws IOException {
        Path archive = Files.writeString(tmp.resolve("my shop.war"), "war");

        IOException e = assertThrows(IOException.class,
                () -> EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive, jar(), STANDARD));

        assertThat(e.getMessage(), containsString("<finalName>"));
    }

    @Test
    void theWorkingDirectoriesOfMavensThatEndedAreRemoved() throws Exception {
        Path work = tmp.resolve("work");
        Process ended = new ProcessBuilder(javaExecutable(), "-version").start();
        ended.waitFor();
        Path stale = Files.createDirectories(work.resolve("run-" + ended.pid()));
        Path live = Files.createDirectories(work.resolve("run-" + ProcessHandle.current().pid()));
        Path other = Files.createDirectories(work.resolve("run-other"));
        Path own = Files.createDirectories(work.resolve("run-" + OWNER)).resolve("leftover.txt");
        Files.writeString(own, "of a run killed before");
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(work, OWNER, archive, jar(), STANDARD)) {
            assertThat(Files.exists(stale), is(false));
            assertThat(Files.exists(live), is(true));
            assertThat(Files.exists(other), is(true));
            assertThat(Files.exists(own), is(false));
        }
    }

    /** A pool slot's child gets its IIOP and JMS ports in its domain directory's domain.xml. */
    @Test
    void anInstallsChildOnASlotHasItsPortsInItsDomainXml() throws Exception {
        Path home = install(tmp.resolve("glassfish8"), DOMAIN_XML);
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive,
                EmbeddedGlassFish.install(tmp, home, trustStore(tmp.resolve("custom.p12"), "secret"), "secret"),
                SLOT)) {
            String domainXml = Files.readString(workDir.dir().resolve("domain/config/domain.xml"));
            assertThat(domainXml, containsString("id=\"orb-listener-1\" port=\"14851\""));
            assertThat(domainXml, containsString("id=\"SSL\" port=\"14852\""));
            assertThat(domainXml, containsString("id=\"SSL_MUTUALAUTH\" port=\"14853\""));
            assertThat(domainXml, containsString("name=\"default_JMS_host\" port=\"14854\""));
        }
    }

    /** So does the JAR's, which then gets a domain directory, from its own domain.xml, and keeps its truststore. */
    @Test
    void theJarsChildOnASlotGetsADomainDirectory() throws Exception {
        Path jar = jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), DOMAIN_XML);
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive,
                EmbeddedGlassFish.jar(tmp, jar, trustStore(tmp.resolve("custom.p12"), "secret"), "secret"), SLOT)) {
            Path domain = workDir.dir().resolve(EmbeddedWorkDir.DOMAIN_DIR);
            assertThat(names(workDir.dir()), containsInAnyOrder("shop.war", EmbeddedWorkDir.TRUST_STORE,
                    EmbeddedWorkDir.DOMAIN_DIR));
            assertThat(names(domain.resolve("config")), containsInAnyOrder("domain.xml", "keyfile", "login.conf"));
            assertThat(Files.readString(domain.resolve("config/domain.xml")),
                    containsString("id=\"orb-listener-1\" port=\"14851\""));
            assertThat(Files.isDirectory(domain.resolve("docroot")), is(true));
        }
    }

    /** A host boots the JAR on its domain directory, and selects a copy of the truststore itself. */
    @Test
    void aHostOfTheJarGetsADomainDirectoryAndATruststore() throws Exception {
        Path jar = jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), DOMAIN_XML);

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.forHost(tmp.resolve("work"), OWNER,
                EmbeddedGlassFish.jar(tmp, jar, trustStore(tmp.resolve("custom.p12"), "secret"), "secret"), SLOT,
                null, null)) {
            assertThat(workDir.dir().getFileName().toString(), startsWith("run-" + OWNER + "-"));
            assertThat(workDir.archiveName(), nullValue());
            assertThat(names(workDir.dir()), containsInAnyOrder(EmbeddedWorkDir.TRUST_STORE,
                    EmbeddedWorkDir.DOMAIN_DIR));
            assertThat(Files.readString(workDir.domainDir().resolve("config/domain.xml")),
                    containsString("id=\"orb-listener-1\" port=\"14851\""));
            assertThat(load(workDir.dir().resolve(EmbeddedWorkDir.TRUST_STORE), "changeit").getCertificate("idp"),
                    equalTo(certificate()));
        }
    }

    /**
     * An instance root of the user's own is copied, so test JVMs on other
     * slots don't share it, and the copy gets the slot's ports and the
     * pool's truststore. The user's keystore stays.
     */
    @Test
    void aHostCopiesAnInstanceRoot() throws Exception {
        Path home = install(tmp.resolve("glassfish8"), "<domain embedded=\"true\"/>");
        Path template = tmp.resolve("instance");
        Files.createDirectories(template.resolve("config"));
        Files.writeString(template.resolve("config/domain.xml"), DOMAIN_XML);
        Files.writeString(template.resolve("config/keystore.p12"), "key of the user");
        Files.writeString(template.resolve("config/keyfile"), "users of the user");
        Files.writeString(template.resolve("config/login.conf"), "logins of the user");
        Files.createDirectories(template.resolve("lib"));
        Files.writeString(template.resolve("lib/driver.jar"), "driver");

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.forHost(tmp.resolve("work"), OWNER,
                EmbeddedGlassFish.install(tmp, home, trustStore(tmp.resolve("custom.p12"), "secret"), "secret"),
                SLOT, template, null)) {
            Path domain = workDir.domainDir();
            assertThat(Files.readString(domain.resolve("lib/driver.jar")), equalTo("driver"));
            assertThat(Files.readString(domain.resolve("config/keystore.p12")), equalTo("key of the user"));
            assertThat(Files.readString(domain.resolve("config/keyfile")), equalTo("users of the user"));
            assertThat(Files.readString(domain.resolve("config/login.conf")), equalTo("logins of the user"));
            assertThat(Files.readString(domain.resolve("config/domain.xml")), containsString("id=\"SSL\" port=\"14852\""));
            assertThat(load(domain.resolve("config/cacerts.p12"), "changeit").getCertificate("idp"),
                    equalTo(certificate()));
            assertThat(Files.isDirectory(domain.resolve("docroot")), is(true));
            assertThat(Files.readString(template.resolve("config/domain.xml")), equalTo(DOMAIN_XML));
        }
    }

    /**
     * A JVM may host GlassFish again: each time in a directory of its own, so
     * a file the last one left open, as on Windows, fails nothing.
     */
    @Test
    void eachGlassFishAHostBootsGetsADirectoryOfItsOwn() throws Exception {
        Path jar = jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), DOMAIN_XML);
        EmbeddedGlassFish glassfish = EmbeddedGlassFish.jar(tmp, jar, null, null);

        try (EmbeddedWorkDir first = EmbeddedWorkDir.forHost(tmp.resolve("work"), OWNER, glassfish, SLOT, null, null);
                EmbeddedWorkDir second = EmbeddedWorkDir.forHost(tmp.resolve("work"), OWNER, glassfish, SLOT, null,
                        null)) {
            assertThat(second.dir(), not(equalTo(first.dir())));
            assertThat(Files.exists(first.dir()), is(false));
        }
    }

    @Test
    void aHostRunsOnACopyOfADomainXml() throws Exception {
        Path jar = jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), "<domain embedded=\"true\"/>");
        Path template = Files.writeString(tmp.resolve("my-domain.xml"), DOMAIN_XML);

        try (EmbeddedWorkDir workDir = EmbeddedWorkDir.forHost(tmp.resolve("work"), OWNER,
                EmbeddedGlassFish.jar(tmp, jar, null, null), SLOT, null, template)) {
            assertThat(Files.readString(workDir.domainDir().resolve("config/domain.xml")),
                    containsString("name=\"default_JMS_host\" port=\"14854\""));
            assertThat(Files.readString(template), equalTo(DOMAIN_XML));
        }
    }

    /** A domain.xml that isn't there fails it, and leaves no half-made directory behind. */
    @Test
    void aHostWhoseDomainXmlIsMissingLeavesNothingBehind() throws Exception {
        Path jar = jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"), "<domain embedded=\"true\"/>");
        Path work = tmp.resolve("work");

        assertThrows(IOException.class, () -> EmbeddedWorkDir.forHost(work, OWNER,
                EmbeddedGlassFish.jar(tmp, jar, null, null), SLOT, null, tmp.resolve("missing-domain.xml")));

        try (Stream<Path> entries = Files.list(work)) {
            assertThat(entries.collect(Collectors.toList()), empty());
        }
    }

    @Test
    void closingRemovesTheDirectory() throws IOException {
        Path archive = Files.writeString(tmp.resolve("shop.war"), "war");
        EmbeddedWorkDir workDir = EmbeddedWorkDir.create(tmp.resolve("work"), OWNER, archive, jar(), STANDARD);

        workDir.close();

        assertThat(Files.exists(workDir.dir()), is(false));
        assertThat(Files.isDirectory(tmp.resolve("work")), is(true));
    }

    /** A truststore that {@code password} opens, with a certificate as {@code idp}. */
    private static Path trustStore(Path file, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("idp", certificate());
        try (OutputStream out = Files.newOutputStream(file)) {
            store.store(out, password.toCharArray());
        }
        return file;
    }

    private static Certificate certificate() throws Exception {
        Path pem = Paths.get(EmbeddedWorkDirTest.class.getResource("/certs/trusted-a.pem").toURI());
        try (InputStream in = Files.newInputStream(pem)) {
            return CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    /** The login modules of {@code name} in {@code loginConf}, as JAAS reads them. */
    private static List<String> loginModules(Path loginConf, String name) throws Exception {
        AppConfigurationEntry[] entries = Configuration.getInstance("JavaLoginConfig",
                new URIParameter(loginConf.toUri())).getAppConfigurationEntry(name);
        assertThat(name, entries, not(nullValue()));
        return Stream.of(entries).map(AppConfigurationEntry::getLoginModuleName).collect(Collectors.toList());
    }

    private static KeyStore load(Path trustStore, String password) throws Exception {
        return KeyStore.getInstance(trustStore.toFile(), password.toCharArray());
    }

    private EmbeddedGlassFish jar() throws IOException {
        return EmbeddedGlassFish.jar(tmp, jar(tmp.resolve("glassfish-embedded-all-8.0.5.jar"),
                "<domain embedded=\"true\"/>"), null, null);
    }

    /** An install with domain1's keystore, and a kernel.jar with Embedded's {@code domainXml}, unless {@code null}. */
    private static Path install(Path home, String domainXml) throws IOException {
        Path config = Files.createDirectories(home.resolve(EmbeddedGlassFish.DOMAIN_CONFIG));
        Files.writeString(config.resolve("keystore.p12"), "key of s1as");
        Path modules = Files.createDirectories(home.resolve("glassfish/modules"));
        jar(modules.resolve("kernel.jar"), domainXml);
        return home;
    }

    /** A JAR with Embedded's {@code domainXml}, unless {@code null}. Package-private for other tests. */
    static Path jar(Path file, String domainXml) throws IOException {
        try (ZipOutputStream jar = new ZipOutputStream(Files.newOutputStream(file))) {
            jar.putNextEntry(new ZipEntry((domainXml != null) ? EmbeddedWorkDir.EMBEDDED_DOMAIN_XML
                    : "org/glassfish/x.class"));
            jar.write(((domainXml != null) ? domainXml : "class").getBytes());
            jar.closeEntry();
        }
        return file;
    }

    private static List<String> names(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.map(entry -> entry.getFileName().toString()).collect(Collectors.toList());
        }
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }
}
