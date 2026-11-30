/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import static ee.omnifish.arquillian.container.glassfish.pool.inprocess.it.Http.get;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jboss.arquillian.container.test.api.ContainerController;
import org.jboss.arquillian.container.test.api.Deployer;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.container.test.api.TargetsContainer;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import ee.omnifish.arquillian.container.glassfish.pool.EmbeddedPool;
import ee.omnifish.glassfish.admin.embedded.EmbeddedGlassFish;

/**
 * Containers the test starts and stops itself, with arquillian-manual.xml,
 * one at a time, in one test JVM: GlassFish boots again after it stopped, as
 * in a failsafe JVM that runs another suite, it runs on a domain.xml or an
 * instance root of the user's own with the leased slot's ports, the test
 * JVM hosts one GlassFish at a time, and a start whose listener doesn't open
 * fails, and leaves the slot to the next.
 */
@ExtendWith(ArquillianExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@RunAsClient
public class ManualIT {

    private static final Path USER_CONFIG = Paths.get(System.getProperty("pool.it.userConfig"));

    /** With the overlay, GlassFish runs from the static shell, which serves HTTPS too. */
    private static final boolean SHELL = Boolean.getBoolean("pool.it.overlay");

    /** An address no machine has (RFC 5737), where binding fails, as on a port that's taken. */
    private static final String UNBINDABLE = "192.0.2.1";

    /** The HTTP port of the slot whose start failed. */
    private static int failedSlotsHttpPort;

    @ArquillianResource
    private ContainerController controller;

    @ArquillianResource
    private Deployer deployer;

    @Deployment(name = "restarted", managed = false, testable = false)
    @TargetsContainer("restartable")
    public static WebArchive restarted() {
        return Archives.marked("restarted.war", "restarted");
    }

    @Deployment(name = "on-domain-xml", managed = false, testable = false)
    @TargetsContainer("with-domain-xml")
    public static WebArchive onDomainXml() {
        return Archives.marked("on-domain-xml.war", "on-domain-xml");
    }

    @Deployment(name = "on-instance-root", managed = false, testable = false)
    @TargetsContainer("with-instance-root")
    public static WebArchive onInstanceRoot() {
        return Archives.marked("on-instance-root.war", "on-instance-root");
    }

    /**
     * Embedded's own domain.xml, from the GlassFish the pool staged, in an
     * instance root, as a user's domain.xml, whose listeners are named as a
     * distribution's domain1 names them, and with a listener GlassFish can't
     * bind: HTTP for the JAR, HTTPS for the static shell, where HTTP works.
     */
    @BeforeAll
    static void writeUserConfig() throws IOException {
        Path instanceConfig = Files.createDirectories(USER_CONFIG.resolve("instance/config"));
        String domainXml = embeddedDomainXml();
        Files.writeString(instanceConfig.resolve("domain.xml"), domainXml);
        Files.writeString(USER_CONFIG.resolve("domain.xml"), domainXml
                .replace("https-listener", "http-listener-2")
                .replaceAll("http-listener(?![-\\w])", "http-listener-1"));
        Files.writeString(USER_CONFIG.resolve("instance/marker.txt"), "the user's");
        Files.writeString(USER_CONFIG.resolve("unbindable-domain.xml"),
                unbindable(domainXml, SHELL ? "https-listener" : "http-listener"));
    }

    /** Embedded's own domain.xml, which the test class path doesn't have: GlassFish runs from the stage. */
    private static String embeddedDomainXml() throws IOException {
        EmbeddedGlassFish glassfish = EmbeddedPool.read(Paths.get(System.getProperty("gf.pool.dir"))).orElseThrow();
        List<Path> classPath = glassfish.classPath();
        URL[] urls = new URL[classPath.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = classPath.get(i).toUri().toURL();
        }
        try (URLClassLoader loader = new URLClassLoader(urls, null);
                InputStream in = loader.getResourceAsStream("org/glassfish/embed/domain.xml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** {@code domainXml} with the network listener {@code name} on {@link #UNBINDABLE}. */
    private static String unbindable(String domainXml, String name) {
        Matcher listener = Pattern.compile("<network-listener\\b[^>]*\\bname=\"" + name + "\"[^>]*>")
                .matcher(domainXml);
        StringBuilder unbindable = new StringBuilder();
        while (listener.find()) {
            String tag = listener.group().replaceAll("\\s+address=\"[^\"]*\"", "")
                    .replaceFirst("<network-listener", "<network-listener address=\"" + UNBINDABLE + "\"");
            listener.appendReplacement(unbindable, Matcher.quoteReplacement(tag));
        }
        listener.appendTail(unbindable);
        return unbindable.toString();
    }

    @Test
    @Order(1)
    public void startTheFirstTime() {
        controller.start("restartable");
        deployer.deploy("restarted");
    }

    @Test
    @Order(2)
    public void servesTheFirstTime(@ArquillianResource @OperateOnDeployment("restarted") URL url) throws Exception {
        assertThat(get(url, "marker"), equalTo("restarted"));
    }

    /** Stopping shut GlassFish down, and gave the JVM back its system properties, so it boots again. */
    @Test
    @Order(3)
    public void startAgainAfterAStop() {
        deployer.undeploy("restarted");
        controller.stop("restartable");
        controller.start("restartable");
        deployer.deploy("restarted");
    }

    @Test
    @Order(4)
    public void servesAgain(@ArquillianResource @OperateOnDeployment("restarted") URL url) throws Exception {
        assertThat(get(url, "marker"), equalTo("restarted"));

        deployer.undeploy("restarted");
        controller.stop("restartable");
    }

    @Test
    @Order(5)
    public void startOnADomainXmlOfTheUsers() {
        controller.start("with-domain-xml");
        deployer.deploy("on-domain-xml");
    }

    /** Its listeners take the leased slot's ports, whatever the domain.xml says, and whatever it names them. */
    @Test
    @Order(6)
    public void servesOnTheLeasedPortWithADomainXmlOfTheUsers(
            @ArquillianResource @OperateOnDeployment("on-domain-xml") URL url) throws Exception {
        assertThat(get(url, "marker"), equalTo("on-domain-xml"));

        deployer.undeploy("on-domain-xml");
        controller.stop("with-domain-xml");
    }

    @Test
    @Order(7)
    public void startOnAnInstanceRootOfTheUsers() {
        controller.start("with-instance-root");
        deployer.deploy("on-instance-root");
    }

    /** On a copy, in the slot's directory, so test JVMs on other slots don't share it. */
    @Test
    @Order(8)
    public void servesOnACopyOfTheUsersInstanceRoot(
            @ArquillianResource @OperateOnDeployment("on-instance-root") URL url) throws Exception {
        assertThat(get(url, "marker"), equalTo("on-instance-root"));

        deployer.undeploy("on-instance-root");
        controller.stop("with-instance-root");
        try (Stream<Path> entries = Files.list(USER_CONFIG.resolve("instance"))) {
            assertThat(entries.map(entry -> entry.getFileName().toString()).collect(Collectors.toList()),
                    containsInAnyOrder("config", "marker.txt"));
        }
    }

    /** Containers that share GlassFish give themselves one slotGroup; one on another slot is refused. */
    @Test
    @Order(9)
    public void aSecondGlassFishOnAnotherSlotIsRefused() {
        controller.start("restartable");
        try {
            // Arquillian passes the container's LifecycleException on as it is.
            Exception e = assertThrows(Exception.class, () -> controller.start("with-domain-xml"));

            assertThat(messages(e), containsString("hosts one at a time"));
        } finally {
            controller.stop("restartable");
        }
    }

    /**
     * The start fails, and releases the slot, whose HTTP port is free again:
     * where GlassFish says it started although a listener didn't open, as
     * GlassFish 7.1, 8.0 and 9.0's milestones do, because the container finds
     * the port closed; where GlassFish fails its start itself, with that.
     */
    @Test
    @Order(10)
    public void aStartWhoseListenerDoesntOpenFails() {
        Exception e = assertThrows(Exception.class, () -> controller.start("listener-unbindable"));

        String messages = messages(e);
        Matcher closed = Pattern.compile("nothing accepts connections on its (HTTPS?) port (\\d+)").matcher(messages);
        Matcher unbound = Pattern.compile(Pattern.quote(UNBINDABLE) + ":(\\d+)").matcher(messages);
        int port;
        if (closed.find()) {
            assertThat(closed.group(1), equalTo(SHELL ? "HTTPS" : "HTTP"));
            port = Integer.parseInt(closed.group(2));
        } else {
            assertTrue(unbound.find(), messages);
            port = Integer.parseInt(unbound.group(1));
        }
        // In the pool's layout, a slot's HTTPS port comes right after its HTTP port.
        failedSlotsHttpPort = port - (SHELL ? 1 : 0);
        assertFalse(answers(failedSlotsHttpPort), "port " + failedSlotsHttpPort + " still answers");
    }

    @Test
    @Order(11)
    public void startAfterAFailedStart() {
        controller.start("restartable");
        deployer.deploy("restarted");
    }

    /** On the slot the failed start released. */
    @Test
    @Order(12)
    public void servesOnTheSlotTheFailedStartReleased(@ArquillianResource @OperateOnDeployment("restarted") URL url)
            throws Exception {
        assertThat(get(url, "marker"), equalTo("restarted"));
        assertThat(url.getPort(), equalTo(failedSlotsHttpPort));

        deployer.undeploy("restarted");
        controller.stop("restartable");
    }

    private static boolean answers(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String messages(Throwable e) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }
}
