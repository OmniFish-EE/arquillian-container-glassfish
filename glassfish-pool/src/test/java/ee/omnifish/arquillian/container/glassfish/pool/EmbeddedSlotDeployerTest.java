/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.jboss.arquillian.container.spi.client.container.DeploymentException;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.arquillian.container.spi.client.protocol.metadata.ProtocolMetaData;
import org.jboss.arquillian.container.spi.client.protocol.metadata.Servlet;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ee.omnifish.glassfish.admin.embedded.EmbeddedGlassFish;
import ee.omnifish.glassfish.admin.embedded.EmbeddedProcesses;

/** Deployments to a slot for GlassFish Embedded, with a stand-in for its JAR ({@link FakeEmbedded}). */
class EmbeddedSlotDeployerTest {

    @TempDir
    Path tmp;

    private Path stage;
    private Path pool;
    private EmbeddedGlassFish glassfish;
    private PoolConfig config;
    private SlotLeaser leaser;
    private SlotLease lease;
    private EmbeddedSlotDeployer deployer;

    /** A pool of one Embedded slot, which grows when a deployment needs another, and the container's lease of it. */
    @BeforeEach
    void leaseSlot() throws Exception {
        stage = Files.createDirectories(tmp.resolve("dist"));
        glassfish = EmbeddedGlassFish.jar(stage, FakeEmbedded.jar(tmp.resolve("fake")), null, null);
        pool = tmp.resolve("pool");
        EmbeddedPool.write(pool, glassfish, "embedded");
        config = configWithFreeHttpPorts();
        PoolBootstrap.up(config);
        leaser = new SlotLeaser(config, 30);
        lease = leaser.lease();
        deployer = new EmbeddedSlotDeployer(lease, leaser, glassfish, config, new GlassFishPoolConfiguration());
    }

    @AfterEach
    void releaseSlot() {
        deployer.close();
        lease.close();
    }

    /**
     * Two archives of a test run at once: the second gets a slot of its own,
     * the pool growing for it, with its own port and log, and the test JVM's
     * slot stays the container's.
     */
    @Test
    void aSecondArchiveRunsOnASlotOfItsOwn() throws Exception {
        ProtocolMetaData first = deployer.deploy(war("first.war"));
        ProtocolMetaData second = deployer.deploy(war("second.war"));

        assertThat(port(first), equalTo(lease.ports().httpPort()));
        assertThat(port(second), equalTo(config.httpPort(2)));
        assertThat(serving(1), hasSize(1));
        assertThat(serving(2), hasSize(1));
        assertThat(Files.readString(slotDir(1).resolve(EmbeddedSlotDeployer.LOG_FILE)), containsString("[name=first"));
        assertThat(Files.readString(slotDir(2).resolve(EmbeddedSlotDeployer.LOG_FILE)), containsString("[name=second"));
        assertThat(System.getProperty("gf.pool.slot"), equalTo("1"));
    }

    /** A free slot is taken before the pool grows. */
    @Test
    void aSecondArchiveTakesAFreeSlot() throws Exception {
        PoolBootstrap.up(config(2, config.adminPortBase()));

        deployer.deploy(war("first.war"));
        ProtocolMetaData second = deployer.deploy(war("second.war"));

        assertThat(port(second), equalTo(config.httpPort(2)));
        assertThat(Files.exists(slotDir(3)), is(false));
        assertThat(System.getProperty("gf.pool.slot"), equalTo("1"));
    }

    /** Its undeploy hands the second archive's slot back at once, while the first archive runs on. */
    @Test
    void theSecondArchivesUndeployHandsItsSlotBack() throws Exception {
        WebArchive second = war("second.war");
        deployer.deploy(war("first.war"));
        deployer.deploy(second);
        ProcessHandle secondChild = serving(2).get(0);

        deployer.undeploy(second);

        assertThat(secondChild.isAlive(), is(false));
        assertThat(ForeignJvm.canLock(PoolPaths.lockFile(pool, 2)), is(true));
        assertThat(serving(1), hasSize(1));
    }

    /** Once the first archive is undeployed, a third takes the container's slot, while the second runs on. */
    @Test
    void aThirdArchiveTakesTheContainersSlotOnceItsFree() throws Exception {
        WebArchive first = war("first.war");
        deployer.deploy(first);
        deployer.deploy(war("second.war"));
        ProcessHandle secondChild = serving(2).get(0);

        deployer.undeploy(first);
        WebArchive third = war("third.war");
        ProtocolMetaData thirdsMetaData = deployer.deploy(third);

        assertThat(port(thirdsMetaData), equalTo(lease.ports().httpPort()));
        assertThat(lease.child(), equalTo(third.getId()));
        assertThat(secondChild.isAlive(), is(true));
    }

    /**
     * A deployment that fails on a slot of its own leaves the first archive
     * running, and nothing of its own: no child, no work directory, and the
     * slot free. The undeploy Arquillian calls after the failure ends nothing.
     */
    @Test
    void aFailedStartOnASlotOfItsOwnHandsTheSlotBack() throws Exception {
        WebArchive broken = war("broken.war");
        deployer.deploy(war("first.war"));

        assertThrows(DeploymentException.class, () -> deployer.deploy(broken));

        assertThat(serving(1), hasSize(1));
        assertThat(serving(2), hasSize(0));
        assertThat(workDirs(2), hasSize(0));
        assertThat(ForeignJvm.canLock(PoolPaths.lockFile(pool, 2)), is(true));
        deployer.undeploy(broken);
        assertThat(serving(1), hasSize(1));
    }

    /**
     * A deployment that fails before its child starts, as when something
     * answers on its slot's port, hands that slot back too, and says which
     * port, on which slot.
     */
    @Test
    void aDeploymentThatFailsBeforeItsChildStartsHandsItsSlotBack() throws Exception {
        deployer.deploy(war("first.war"));

        try (ServerSocket taken = new ServerSocket(config.httpPort(2), 50, InetAddress.getLoopbackAddress())) {
            DeploymentException failed = assertThrows(DeploymentException.class,
                    () -> deployer.deploy(war("second.war")));

            assertThat(failed.getMessage(), containsString("Something already answers on port "
                    + config.httpPort(2) + " of pool slot 2"));
        }
        assertThat(ForeignJvm.canLock(PoolPaths.lockFile(pool, 2)), is(true));
        assertThat(serving(1), hasSize(1));
    }

    @Test
    void anInvalidArchivePathHandsTheExtraSlotBack() throws Exception {
        deployer.deploy(war("first.war"));
        WebArchive invalid = war("invalid\0name.war");

        DeploymentException failed = assertThrows(DeploymentException.class, () -> deployer.deploy(invalid));

        assertThat(failed.getCause(), instanceOf(InvalidPathException.class));
        assertThat(ForeignJvm.canLock(PoolPaths.lockFile(pool, 2)), is(true));
        assertThat(serving(1), hasSize(1));
    }

    /** An archive deployed again while it runs fails, and leaves its child, and its slot, as they are. */
    @Test
    void anArchiveThatRunsDoesntDeployAgain() throws Exception {
        WebArchive first = war("first.war");
        deployer.deploy(first);
        ProcessHandle child = serving(1).get(0);

        DeploymentException again = assertThrows(DeploymentException.class, () -> deployer.deploy(first));

        assertThat(again.getMessage(), containsString("runs already on GlassFish Embedded, on pool slot 1"));
        assertThat(child.isAlive(), is(true));
        assertThat(lease.child(), equalTo(first.getId()));
        assertThat(Files.exists(slotDir(2)), is(false));
        deployer.undeploy(first);
        assertThat(child.isAlive(), is(false));
    }

    /** As when the container stops without undeploying: every child ends, and every slot leased for one goes back. */
    @Test
    void closeEndsEveryChildAndHandsTheirSlotsBack() throws Exception {
        deployer.deploy(war("first.war"));
        deployer.deploy(war("second.war"));
        ProcessHandle first = serving(1).get(0);
        ProcessHandle second = serving(2).get(0);

        deployer.close();

        assertThat(first.isAlive(), is(false));
        assertThat(second.isAlive(), is(false));
        assertThat(lease.child(), nullValue());
        assertThat(ForeignJvm.canLock(PoolPaths.lockFile(pool, 2)), is(true));
    }

    /**
     * Containers that share the slot through {@code slotGroup}: an archive of
     * the second gets a slot of its own while the first's runs, and closing
     * the first leaves it running.
     */
    @Test
    void containersThatShareTheSlotEachEndTheirOwnChildren() throws Exception {
        EmbeddedSlotDeployer sibling = new EmbeddedSlotDeployer(lease, leaser, glassfish, config,
                new GlassFishPoolConfiguration());
        try {
            deployer.deploy(war("first.war"));
            ProtocolMetaData second = sibling.deploy(war("second.war"));
            ProcessHandle first = serving(1).get(0);
            ProcessHandle secondChild = serving(2).get(0);
            assertThat(port(second), equalTo(config.httpPort(2)));

            deployer.close();

            assertThat(first.isAlive(), is(false));
            assertThat(secondChild.isAlive(), is(true));
        } finally {
            sibling.close();
        }
    }

    /** Its servlets come at the context root GlassFish gave it, as the Servlet protocol and the URLs need them. */
    @Test
    void aDeployedWarsServletsAreAtItsContextRoot() throws Exception {
        ProtocolMetaData metaData = deployer.deploy(war("shop.war"));

        HTTPContext context = metaData.getContexts(HTTPContext.class).iterator().next();
        assertThat(context.getHost(), equalTo("localhost"));
        assertThat(context.getPort(), equalTo(lease.ports().httpPort()));
        assertThat(context.getServletByName("StandIn").getContextRoot(), equalTo("/shop"));
        assertThat(Files.readString(lease.slotDir().resolve(EmbeddedSlotDeployer.LOG_FILE)),
                containsString("[name=shop"));
    }

    /** No undeploy may follow, so the failed start ends its child, and the slot takes the next archive. */
    @Test
    void aFailedStartEndsItsChildAndReleasesTheSlot() throws Exception {
        DeploymentException failed = assertThrows(DeploymentException.class, () -> deployer.deploy(war("broken.war")));

        assertThat(failed.getMessage(), containsString("GlassFish Embedded ended with exit code 1 before it started"));
        assertThat(failed.getMessage(), containsString("SEVERE: the archive is broken"));
        assertThat(lease.child(), nullValue());
        assertThat(EmbeddedProcesses.serving(stage, lease.slotDir()), hasSize(0));
        deployer.deploy(war("shop.war"));
    }

    /**
     * A deploy that GlassFish fails says GlassFish's message, in the root
     * cause too, where a transformer, as the CDI TCK's, looks for a CDI
     * definition or deployment failure.
     */
    @Test
    void aFailedDeploySaysGlassFishsMessage() throws Exception {
        DeploymentException failed = assertThrows(DeploymentException.class,
                () -> deployer.deploy(war("invalid.war")));

        Throwable root = failed;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertThat(root.getMessage(), equalTo("GlassFish Embedded's deploy failed: " + FakeEmbedded.INVALID));
        assertThat(failed.getMessage(), startsWith("Could not deploy invalid.war on GlassFish Embedded, on pool "
                + "slot 1: GlassFish Embedded's deploy failed: " + FakeEmbedded.INVALID + "\nIts last lines, of "));
        assertThat(lease.child(), nullValue());
    }

    /** As a child its test JVM left running before down ended it: the deployment fails, naming the port. */
    @Test
    void aDeploymentFailsWhenSomethingAnswersOnTheSlotsPort() throws Exception {
        try (ServerSocket taken = new ServerSocket(lease.ports().httpPort(), 50, InetAddress.getLoopbackAddress())) {
            DeploymentException failed = assertThrows(DeploymentException.class, () -> deployer.deploy(war("a.war")));

            assertThat(failed.getMessage(), containsString("Something already answers on port "
                    + lease.ports().httpPort() + " of pool slot 1"));
            assertThat(lease.child(), nullValue());
        }
    }

    @Test
    void aSlotsChildIsClaimedByOneArchiveAtATime() {
        assertThat(lease.claimChild("first"), is(true));
        assertThat(lease.claimChild("second"), is(false));

        lease.releaseChild("second");
        assertThat(lease.child(), equalTo("first"));

        lease.releaseChild("first");
        assertThat(lease.claimChild("second"), is(true));
    }

    /** GlassFish names an EAR after its application.xml, and anything else after its file. */
    @Test
    void theApplicationIsNamedAsGlassFishWouldNameIt() throws IOException {
        Path named = ear(tmp.resolve("named.ear"), "<application xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" "
                + "version=\"10\"><application-name>shop-app</application-name></application>");
        Path unnamed = ear(tmp.resolve("unnamed.ear"), null);

        assertThat(EmbeddedSlotDeployer.applicationName("named.ear", named), equalTo("shop-app"));
        assertThat(EmbeddedSlotDeployer.applicationName("unnamed.ear", unnamed), equalTo("unnamed"));
        assertThat(EmbeddedSlotDeployer.applicationName("shop.war", tmp.resolve("shop.war")), equalTo("shop"));
    }

    @Test
    void eachServletIsAtItsModulesContextRoot() {
        Map<String, List<String>> servlets = new LinkedHashMap<>();
        servlets.put("/alpha", List.of("AlphaServlet", "ArquillianServletRunnerEE9"));
        servlets.put("/beta-root", List.of("BetaServlet"));

        HTTPContext context = EmbeddedSlotDeployer.metaData(14850, true, servlets).getContexts(HTTPContext.class)
                .iterator().next();

        assertThat(context.getScheme(), equalTo("https"));
        assertThat(context.getServletByName("ArquillianServletRunnerEE9").getContextRoot(), equalTo("/alpha"));
        assertThat(context.getServletByName("BetaServlet").getContextRoot(), equalTo("/beta-root"));
        assertThat(context.getServlets().stream().map(Servlet::getName).collect(Collectors.toList()),
                containsInAnyOrder("AlphaServlet", "ArquillianServletRunnerEE9", "BetaServlet"));
    }

    private PoolConfig config(int size, int basePort) {
        return new PoolConfig(pool, null, size, basePort, PoolConfig.DEFAULT_PORT_STRIDE, SlotSetup.NONE, false,
                false, true);
    }

    private Path slotDir(int slot) {
        return PoolPaths.slotDir(pool, slot);
    }

    /** The children the stage directory records as serving {@code slot}. */
    private List<ProcessHandle> serving(int slot) {
        return EmbeddedProcesses.serving(stage, slotDir(slot));
    }

    /** The working directories the children of {@code slot} left. */
    private List<Path> workDirs(int slot) throws IOException {
        try (Stream<Path> entries = Files.list(slotDir(slot))) {
            return entries.filter(entry -> entry.getFileName().toString().startsWith("run-"))
                    .collect(Collectors.toList());
        }
    }

    private static int port(ProtocolMetaData metaData) {
        return metaData.getContexts(HTTPContext.class).iterator().next().getPort();
    }

    private static WebArchive war(String name) {
        return ShrinkWrap.create(WebArchive.class, name).addAsWebResource(new StringAsset(name), "index.html");
    }

    /** An EAR with {@code applicationXml} as its descriptor, unless that's {@code null}. */
    private static Path ear(Path file, String applicationXml) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry(applicationXml != null ? "META-INF/application.xml" : "web.war"));
            out.write((applicationXml != null ? applicationXml : "war").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return file;
    }

    private PoolConfig configWithFreeHttpPorts() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            PoolConfig candidate = config(1, ThreadLocalRandom.current().nextInt(15000, 30000));
            try (ServerSocket first = new ServerSocket(candidate.httpPort(1));
                 ServerSocket second = new ServerSocket(candidate.httpPort(2))) {
                return candidate;
            } catch (BindException e) {
                // Try another base if either slot's HTTP port is occupied.
            }
        }
        throw new IOException("Could not find two free HTTP ports for the Embedded pool test");
    }
}
