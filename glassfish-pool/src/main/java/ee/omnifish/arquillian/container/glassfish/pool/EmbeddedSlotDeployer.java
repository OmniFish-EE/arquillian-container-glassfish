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

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.jboss.arquillian.container.spi.client.container.DeploymentException;
import org.jboss.arquillian.container.spi.client.protocol.metadata.HTTPContext;
import org.jboss.arquillian.container.spi.client.protocol.metadata.ProtocolMetaData;
import org.jboss.arquillian.container.spi.client.protocol.metadata.Servlet;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.exporter.ZipExporter;

import ee.omnifish.glassfish.admin.ServerLogTailer;
import ee.omnifish.glassfish.admin.embedded.EarWebModules;
import ee.omnifish.glassfish.admin.embedded.EmbeddedChild;
import ee.omnifish.glassfish.admin.embedded.EmbeddedChild.StartFailedException;
import ee.omnifish.glassfish.admin.embedded.EmbeddedCommand;
import ee.omnifish.glassfish.admin.embedded.EmbeddedGlassFish;
import ee.omnifish.glassfish.admin.embedded.EmbeddedPorts;
import ee.omnifish.glassfish.admin.embedded.EmbeddedWorkDir;

/**
 * Deploys archives to leased slots for GlassFish Embedded: each deployment
 * starts a child of its own, on a slot's ports, with the archive, the way
 * GlassFish Embedded runs an application from the command line, and the
 * undeploy ends it. Nothing is deployed to a child that runs.
 *
 * <p>A slot runs one child at a time. An archive takes the container's own
 * slot when no other archive's child runs there; otherwise it gets a slot of
 * its own, which the deployer leases for it, the pool growing when every slot
 * is busy, and which its undeploy hands back. So each archive deployed while
 * another runs has a GlassFish, ports and a URL of its own. A deployment that
 * fails ends the child it started, and gives up its slot, as no undeploy may
 * follow.
 *
 * <p>A child's output goes to its slot's {@code slot-N/glassfish-embedded.log},
 * and with {@code serverLogToConsole} to the console too. A start that fails
 * says the last lines in its exception.
 */
final class EmbeddedSlotDeployer {

    private static final Logger LOG = Logger.getLogger(EmbeddedSlotDeployer.class.getName());

    /** How long a child gets to deploy its archive. */
    private static final Duration START_TIMEOUT = Duration.ofMinutes(5);

    /** The output of the slot's last child, in the slot's directory. */
    static final String LOG_FILE = "glassfish-embedded.log";

    private final SlotLease primary;
    private final SlotLeaser leaser;
    private final EmbeddedGlassFish glassfish;
    private final PoolConfig poolConfig;
    private final GlassFishPoolConfiguration configuration;

    /** The children of the archives this deployer deployed, by their ids. */
    private final Map<String, Deployed> deployed = new HashMap<>();

    /**
     * @param primary the container's own slot, which containers that share it
     *        through {@code slotGroup} share
     * @param leaser leases the slots of the archives deployed while another
     *        archive's child runs on {@code primary}
     */
    EmbeddedSlotDeployer(SlotLease primary, SlotLeaser leaser, EmbeddedGlassFish glassfish, PoolConfig poolConfig,
                         GlassFishPoolConfiguration configuration) {
        this.primary = primary;
        this.leaser = leaser;
        this.glassfish = glassfish;
        this.poolConfig = poolConfig;
        this.configuration = configuration;
    }

    synchronized ProtocolMetaData deploy(Archive<?> archive) throws DeploymentException {
        String id = archive.getId();
        Deployed running = deployed.get(id);
        if (running != null) {
            throw new DeploymentException(archive.getName() + " runs already on GlassFish Embedded, on pool slot "
                    + running.lease.slotIndex() + ": undeploy it before deploying it again");
        }

        SlotLease lease = slotFor(archive);
        boolean own = lease != primary;
        int slot = lease.slotIndex();
        EmbeddedWorkDir workDir = null;
        ChildLog log = null;
        EmbeddedChild child = null;
        Deployed entry = null;
        try {
            Path exported = lease.slotDir().resolve(archive.getName());
            EmbeddedPorts ports = ports(lease);
            requireFree(ports, slot);
            glassfish.requireMainClass();
            String name;
            Map<String, String> webModules;
            try {
                archive.as(ZipExporter.class).exportTo(exported.toFile(), true);
                name = applicationName(archive.getName(), exported);
                webModules = archive.getName().endsWith(".ear") ? EarWebModules.webModules(exported) : Map.of();
                workDir = EmbeddedWorkDir.create(lease.slotDir(), exported, glassfish, ports);
            } finally {
                Files.deleteIfExists(exported);
            }
            boolean war = archive.getName().endsWith(".war");
            EmbeddedCommand command = new EmbeddedCommand(glassfish, archive.getName(), war)
                    .ports(ports)
                    .debug(debug(lease), configuration.isSuspend())
                    .jvmOptions(jvmOptions())
                    .commands(commands())
                    .name(name)
                    .deployOptions(deployOptions(configuration))
                    .listServlets(webModules);
            List<String> line = command.build();
            log = new ChildLog(lease.slotDir().resolve(LOG_FILE), consolePrefix(slot));
            // The child takes the work dir: it removes it as it ends, also when it fails to start.
            EmbeddedWorkDir started = workDir;
            workDir = null;
            child = EmbeddedChild.start(line, started, command.startup(), lease.slotDir(), false, log);
            Thread hook = new Thread(child::close, "glassfish-pool slot " + slot + " child");
            Runtime.getRuntime().addShutdownHook(hook);
            entry = new Deployed(lease, own, child, log, hook);
            deployed.put(id, entry);
            child.awaitStarted(START_TIMEOUT);
            LOG.info("Deployed " + child.name() + " on GlassFish Embedded, on pool slot " + slot
                    + (own ? ", as another archive's runs on the container's slot " + primary.slotIndex() : ""));

            boolean secure = configuration.isHttpsPortAsDefault();
            return metaData(secure ? ports.https() : ports.http(), secure, child.servlets());
        } catch (StartFailedException e) {
            undo(id, entry, lease, own, child, log, workDir, e);
            // The cause says GlassFish's message too: a transformer, as the CDI TCK's, reads the root cause.
            throw new DeploymentException("Could not deploy " + archive.getName() + " on GlassFish Embedded, on pool "
                    + "slot " + slot + ": " + e.getMessage() + "\nIts last lines, of "
                    + lease.slotDir().resolve(LOG_FILE) + ":\n" + String.join("\n", e.lastLines()), e);
        } catch (IOException | RuntimeException | Error e) {
            undo(id, entry, lease, own, child, log, workDir, e);
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new DeploymentException("Could not deploy " + archive.getName() + " on GlassFish Embedded, on "
                    + "pool slot " + slot + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            undo(id, entry, lease, own, child, log, workDir, e);
            Thread.currentThread().interrupt();
            throw new DeploymentException("Interrupted while " + archive.getName() + " deployed", e);
        }
    }

    /**
     * The slot {@code archive} deploys to, claimed for it: the container's,
     * unless another archive's child runs there, and then one leased for it.
     */
    private SlotLease slotFor(Archive<?> archive) throws DeploymentException {
        String id = archive.getId();
        if (primary.claimChild(id)) {
            return primary;
        }

        SlotLease own;
        try {
            own = leaser.leaseForDeployment();
        } catch (IOException | RuntimeException e) {
            throw new DeploymentException("Pool slot " + primary.slotIndex() + " runs another archive on GlassFish "
                    + "Embedded, and no other slot could be leased for " + archive.getName() + ": " + e.getMessage(),
                    e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DeploymentException("Interrupted while leasing a pool slot for " + archive.getName(), e);
        }
        own.claimChild(id);
        return own;
    }

    /**
     * Undo a deployment that failed: through its entry once it has one, or
     * else what it made so far, in the same order. What an undo step throws
     * goes with {@code failure}.
     */
    private void undo(String id, Deployed entry, SlotLease lease, boolean own, EmbeddedChild child, ChildLog log,
            EmbeddedWorkDir workDir, Throwable failure) {
        if (entry != null) {
            undo(failure, () -> end(id));
            return;
        }

        undo(failure, child == null ? null : child::close);
        undo(failure, log == null ? null : log::close);
        undo(failure, workDir == null ? null : workDir::close);
        undo(failure, () -> lease.releaseChild(id));
        undo(failure, own ? lease::close : null);
    }

    /** Run {@code step}, if any, adding what it throws to {@code failure}. */
    private static void undo(Throwable failure, Runnable step) {
        if (step == null) {
            return;
        }

        try {
            step.run();
        } catch (Throwable e) {
            if (failure != e) {
                failure.addSuppressed(e);
            }
        }
    }

    /**
     * End the child of {@code archive}, if this deployer deployed it, and
     * hand a slot leased for it back. An archive whose deployment was refused
     * or failed has none, so nothing ends.
     */
    synchronized void undeploy(Archive<?> archive) {
        Deployed child = deployed.get(archive.getId());
        if (child != null && end(archive.getId())) {
            LOG.info("Ended " + archive.getName() + "'s GlassFish Embedded, on pool slot " + child.lease.slotIndex());
        }
    }

    /** End the children still running, as when the container stops without undeploying. */
    synchronized void close() {
        for (String id : new ArrayList<>(deployed.keySet())) {
            end(id);
        }
    }

    /**
     * End the child of {@code id}, release its claim, and hand a slot leased
     * for it back; false when there's none.
     */
    private boolean end(String id) {
        Deployed child = deployed.remove(id);
        if (child == null) {
            return false;
        }

        try {
            child.close();
        } finally {
            child.lease.releaseChild(id);
            if (child.own) {
                child.lease.close();
            }
        }
        return true;
    }

    /** {@code lease}'s ports, with the debugger's on its slot's debug port. */
    private EmbeddedPorts ports(SlotLease lease) {
        SlotPorts slot = lease.ports();
        int debugPort = (slot.debugPort() > 0) ? slot.debugPort() : poolConfig.debugPort(lease.slotIndex());
        return slot.embeddedPorts(debugPort);
    }

    /** With a debugger when {@code up} gave the slot one, or the test JVM has {@code glassfish.debug}. */
    private boolean debug(SlotLease lease) {
        return lease.ports().debugPort() > 0 || configuration.isDebug();
    }

    /**
     * Fail when something already answers on a port the child would open, as
     * a child its test JVM left running before {@code down} ended it.
     */
    private void requireFree(EmbeddedPorts ports, int slot) throws IOException {
        for (int port : ports.listening(glassfish.isJar())) {
            if (EmbeddedPorts.answers(port)) {
                throw new IOException("Something already answers on port " + port + " of pool slot " + slot
                        + ", where GlassFish Embedded would start");
            }
        }
    }

    /**
     * The JVM options of the slot setup, as {@code domain.xml} would have
     * them for a domain, then those the test JVM sets.
     */
    private List<String> jvmOptions() {
        List<String> options = new ArrayList<>(poolConfig.setup().childJvmOptions());
        for (String property : configuration.getSystemProperyList()) {
            options.add("-D" + property);
        }
        return options;
    }

    /**
     * The slot setup's commands, then the test JVM's: each child is a slot's
     * first start, and a start, so all of them run, before the deploy.
     */
    private List<String> commands() {
        List<String> commands = new ArrayList<>(poolConfig.setup().childCommands());
        commands.addAll(configuration.getPostBootCommandList());
        commands.addAll(configuration.getPostStartCommandList());
        return commands;
    }

    /**
     * The deploy options {@code configuration} sets, as the REST deployment
     * passes them. Package-private for the GlassFish a test JVM hosts.
     */
    static List<String> deployOptions(GlassFishPoolConfiguration configuration) {
        List<String> options = new ArrayList<>();
        if (configuration.getLibraries() != null) {
            options.add("--libraries=" + configuration.getLibraries());
        }
        if (configuration.getProperties() != null) {
            options.add("--properties=" + configuration.getProperties());
        }
        if ("osgi".equals(configuration.getType())) {
            options.add("--type=osgi");
        }
        if (configuration.isAvailabilityEnabled()) {
            options.add("--availabilityenabled=true");
        }
        return options;
    }

    private String consolePrefix(int slot) {
        return configuration.isServerLogToConsole()
                ? ServerLogTailer.prefix("glassfish:slot-" + slot, slot - 1, configuration.isServerLogColor())
                : null;
    }

    /**
     * The name GlassFish gives the archive {@code archiveName}, exported to
     * {@code archive}, when it isn't given one: an EAR's
     * {@code <application-name>}, or else the file name without its
     * extension. Package-private for unit tests.
     */
    static String applicationName(String archiveName, Path archive) throws IOException {
        String name = archiveName.substring(archiveName.lastIndexOf('/') + 1);
        String base = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
        return name.endsWith(".ear") ? EarWebModules.applicationName(archive).orElse(base) : base;
    }

    /**
     * One HTTP context on {@code port}, with each servlet at its module's
     * context root, as Arquillian's Servlet protocol and the injected URLs
     * need them. Package-private for unit tests.
     */
    static ProtocolMetaData metaData(int port, boolean secure, Map<String, List<String>> servlets) {
        HTTPContext context = new HTTPContext("localhost", port, secure);
        servlets.forEach((contextRoot, names) -> names.forEach(name -> context.add(new Servlet(name, contextRoot))));
        ProtocolMetaData metaData = new ProtocolMetaData();
        metaData.addContext(context);
        return metaData;
    }

    /**
     * A deployed archive's child, with the lease of the slot it runs on,
     * whether that's a slot leased for it, its log and the shutdown hook that
     * ends it with the JVM.
     */
    private static final class Deployed {

        final SlotLease lease;
        final boolean own;
        final EmbeddedChild child;
        final ChildLog log;
        final Thread hook;

        Deployed(SlotLease lease, boolean own, EmbeddedChild child, ChildLog log, Thread hook) {
            this.lease = lease;
            this.own = own;
            this.child = child;
            this.log = log;
            this.hook = hook;
        }

        void close() {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is shutting down, and the hook ends the child.
            }
            child.close();
            log.close();
        }
    }

    /**
     * Writes a child's output to the slot's log file, and with a console
     * prefix, to the console too.
     */
    private static final class ChildLog implements Consumer<String> {

        private final BufferedWriter writer;
        private final String consolePrefix;

        ChildLog(Path file, String consolePrefix) throws IOException {
            writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
            this.consolePrefix = consolePrefix;
        }

        @Override
        public synchronized void accept(String line) {
            if (consolePrefix != null) {
                System.out.println(consolePrefix + line);
            }
            try {
                writer.write(line);
                writer.newLine();
                writer.flush();
            } catch (IOException e) {
                // The child's output is still followed, to see it start, also when the log can't take it.
                LOG.log(Level.FINE, "Could not write a GlassFish Embedded child's output to its log", e);
            }
        }

        synchronized void close() {
            try {
                writer.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "Could not close a GlassFish Embedded child's log", e);
            }
        }
    }
}
