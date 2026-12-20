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
import java.lang.System.Logger;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.glassfish.embeddable.BootstrapProperties;
import org.glassfish.embeddable.CommandResult;
import org.glassfish.embeddable.GlassFish;
import org.glassfish.embeddable.GlassFishException;
import org.glassfish.embeddable.GlassFishProperties;
import org.glassfish.embeddable.GlassFishRuntime;

import ee.omnifish.glassfish.admin.DomainXmlEditor;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;

/**
 * GlassFish Embedded in the JVM that asks for it, through GlassFish's
 * embeddable API, as the {@code glassfish-embedded} Arquillian Container runs
 * it: from the test class path, for that container, or from a class loader
 * over the staged JAR or static shell, for the pool's test JVMs and Maven.
 * It starts on the given ports and instance root, deploys and undeploys
 * while it runs, and runs commands.
 *
 * <p>Closing it stops GlassFish, disposes of it, and shuts its runtime down,
 * so that the JVM can boot it again, as a test JVM that Failsafe reuses
 * does. GlassFish's own shutdown hook may have disposed of it first, as on
 * Ctrl+C, which closing tolerates. Then it puts back what GlassFish changed
 * in the JVM: the system properties, and the default TLS context and socket
 * factory, which GlassFish replaces with its own and leaves behind.
 *
 * <p>The JVM keeps one runtime per copy of GlassFish's API, so it hosts one
 * GlassFish at a time.
 *
 * <p>The pool's test JVMs and Maven load GlassFish with {@link #classLoader},
 * so it shares nothing with them but the JDK and its embeddable API.
 */
public final class HostedGlassFish implements AutoCloseable {

    private static final Logger LOG = System.getLogger(HostedGlassFish.class.getName());

    /**
     * The packages of GlassFish's embeddable API that this class calls, and
     * so shares with the GlassFish it hosts: the API itself, and the
     * {@code RuntimeBuilder} that {@code GlassFishRuntime} looks up. Not
     * their subpackages, such as {@code org.glassfish.embeddable.web}, whose
     * types extend GlassFish's own, such as the Servlet API's.
     */
    private static final Set<String> API_PACKAGES = Set.of("org.glassfish.embeddable", "org.glassfish.embeddable.spi");

    /** How long {@link Settings#of} gives GlassFish's listeners to answer after its start. */
    static final Duration LISTENER_TIMEOUT = Duration.ofSeconds(30);

    /** The GlassFish this copy of the class hosts, as GlassFish's runtime takes one at a time. */
    private static HostedGlassFish running;

    private final ClassLoader loader;
    private final GlassFishRuntime runtime;
    private final GlassFish glassfish;
    private final JvmSnapshot snapshot;

    private boolean closed;

    private HostedGlassFish(ClassLoader loader, GlassFishRuntime runtime, GlassFish glassfish, JvmSnapshot snapshot) {
        this.loader = loader;
        this.runtime = runtime;
        this.glassfish = glassfish;
        this.snapshot = snapshot;
    }

    /** What GlassFish boots with. */
    public static final class Settings {

        private Path installRoot;
        private Path instanceRoot;
        private Path configFile;
        private boolean configReadOnly = true;
        private int httpPort;
        private int httpsPort;
        private Duration listenerTimeout;
        private final Map<String, String> systemProperties = new LinkedHashMap<>();

        /** The install root, for an install's static shell that doesn't find it itself. */
        public Settings installRoot(Path installRoot) {
            this.installRoot = installRoot;
            return this;
        }

        /** The instance root, a domain directory, or none for a temporary one of Embedded's own. */
        public Settings instanceRoot(Path instanceRoot) {
            this.instanceRoot = instanceRoot;
            return this;
        }

        /** A {@code domain.xml} to run on instead of the instance root's. */
        public Settings configFile(Path configFile) {
            this.configFile = configFile;
            return this;
        }

        /** Whether GlassFish leaves its {@code domain.xml} as it is; {@code true} by default. */
        public Settings configReadOnly(boolean configReadOnly) {
            this.configReadOnly = configReadOnly;
            return this;
        }

        /** The HTTP listener's port, which applies whatever {@code domain.xml} says; 0 leaves it to that. */
        public Settings httpPort(int httpPort) {
            this.httpPort = httpPort;
            return this;
        }

        /** The HTTPS listener's port, which applies whatever {@code domain.xml} says; 0 leaves it to that. */
        public Settings httpsPort(int httpsPort) {
            this.httpsPort = httpsPort;
            return this;
        }

        /**
         * Make the start wait up to {@code timeout} for the HTTP and HTTPS
         * ports that are set to accept connections, and fail when one doesn't.
         * GlassFish says it started also when a listener failed: it logs the
         * failure, and shuts itself down while its start returns. It's a
         * reachability check only: what answers is GlassFish when nothing
         * answered before the start, which the caller checks. None by default.
         */
        public Settings awaitListeners(Duration timeout) {
            this.listenerTimeout = timeout;
            return this;
        }

        /** A system property of the JVM while GlassFish runs. */
        public Settings systemProperty(String key, String value) {
            systemProperties.put(key, value);
            return this;
        }

        /** The system properties of the JVM while GlassFish runs. Package-private for unit tests. */
        Map<String, String> systemProperties() {
            return Collections.unmodifiableMap(systemProperties);
        }

        /** Each {@code key=value} of {@code properties} as a system property of the JVM while GlassFish runs. */
        public Settings systemProperties(List<String> properties) {
            for (String property : properties) {
                int equals = property.indexOf('=');
                systemProperty((equals < 0) ? property : property.substring(0, equals),
                        (equals < 0) ? "" : property.substring(equals + 1));
            }
            return this;
        }

        /**
         * The truststore that GlassFish's TLS context, which replaces the
         * JVM's default, trusts: GlassFish builds it from
         * {@code javax.net.ssl.trustStore}, and without one, it trusts
         * nothing. An install's static shell sets that to its instance's
         * {@code cacerts.p12} itself.
         */
        public Settings trustStore(Path trustStore, String password) {
            systemProperties.put("javax.net.ssl.trustStore", trustStore.toAbsolutePath().toString());
            systemProperties.put("javax.net.ssl.trustStorePassword", password);
            return this;
        }

        /**
         * What {@code glassfish} boots with on {@code ports}, from
         * {@code workDir}, as {@link EmbeddedWorkDir#forHost} made it: its
         * domain directory, HTTP, and HTTPS except for the JAR, which has no
         * server key, the RMI registry's port when the IIOP and JMS ports
         * move, and for the JAR, the truststore copy in the working directory.
         * The domain directory's {@code login.conf} is the JVM's JAAS login
         * configuration, unless the JVM has one: GlassFish's own would be
         * empty. A system property set after this one replaces it. The start
         * waits {@link #LISTENER_TIMEOUT} for HTTP and HTTPS.
         */
        public static Settings of(EmbeddedGlassFish glassfish, EmbeddedWorkDir workDir, EmbeddedPorts ports) {
            Settings settings = new Settings()
                    .instanceRoot(workDir.domainDir())
                    .httpPort(ports.http())
                    .awaitListeners(LISTENER_TIMEOUT);
            if (!glassfish.isJar()) {
                settings.httpsPort(ports.https());
            }
            if (ports.movesOthers()) {
                settings.systemProperty(EmbeddedCommand.JMS_RMI_PORT_PROPERTY, String.valueOf(ports.jmsRmi()));
            }
            if (System.getProperty(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY) == null) {
                settings.systemProperty(EmbeddedWorkDir.LOGIN_CONFIG_PROPERTY,
                        workDir.loginConf().toAbsolutePath().toString());
            }
            if (glassfish.isJar() && glassfish.trustStore() != null) {
                settings.trustStore(workDir.dir().resolve(EmbeddedWorkDir.TRUST_STORE),
                        EmbeddedWorkDir.TRUST_STORE_PASSWORD);
            }
            return settings;
        }
    }

    /**
     * A class loader over {@code classPath}, as {@link EmbeddedGlassFish#classPath}
     * gives it, for a JVM whose own classes GlassFish mustn't see, as a test
     * JVM's or Maven's. Its parent is the platform class loader, so GlassFish
     * and its applications see neither the tests' libraries nor Maven's or a
     * plugin's, except for GlassFish's embeddable API, the classes of
     * {@link #API_PACKAGES}, which it takes from this class's own class loader
     * when that has them, so this class calls the API directly. Closing it,
     * after the GlassFish it loaded has closed, lets go of its JARs, as
     * Windows needs.
     */
    public static URLClassLoader classLoader(List<Path> classPath) throws IOException {
        URL[] urls = new URL[classPath.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = classPath.get(i).toUri().toURL();
        }
        return new URLClassLoader("glassfish-embedded", urls, new EmbeddableApi(HostedGlassFish.class.getClassLoader()));
    }

    /** The platform class loader, and the classes of {@link #API_PACKAGES} from {@code api}. */
    private static final class EmbeddableApi extends ClassLoader {

        private final ClassLoader api;

        EmbeddableApi(ClassLoader api) {
            super("glassfish-embeddable-api", ClassLoader.getPlatformClassLoader());
            this.api = api;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && API_PACKAGES.contains(name.substring(0, dot))) {
                return api.loadClass(name);
            }
            throw new ClassNotFoundException(name);
        }
    }

    /**
     * Boot GlassFish from {@code loader}, which has its classes, with
     * {@code settings}, and start it. When it doesn't start, whatever it
     * throws, what did is shut down and the JVM restored; an {@link Error}
     * comes out as it is.
     *
     * @throws IOException if it doesn't start, a listener of
     *         {@link Settings#awaitListeners} doesn't answer, or the JVM
     *         hosts a GlassFish already
     */
    public static HostedGlassFish start(ClassLoader loader, Settings settings) throws IOException {
        synchronized (HostedGlassFish.class) {
            if (running != null) {
                throw new IOException("GlassFish Embedded already runs in this JVM, which hosts one at a time");
            }

            JvmSnapshot snapshot = JvmSnapshot.take();
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            GlassFishRuntime runtime = null;
            boolean started = false;
            Throwable failure = null;
            try {
                settings.systemProperties.forEach(System::setProperty);
                thread.setContextClassLoader(loader);
                BootstrapProperties bootstrap = new BootstrapProperties();
                if (settings.installRoot != null) {
                    bootstrap.setInstallRoot(settings.installRoot.toString());
                }
                runtime = GlassFishRuntime.bootstrap(bootstrap, loader);
                GlassFishProperties properties = new GlassFishProperties();
                if (settings.instanceRoot != null) {
                    properties.setInstanceRoot(settings.instanceRoot.toString());
                }
                if (settings.configFile != null) {
                    properties.setConfigFile(settings.configFile.toFile());
                }
                properties.setConfigFileReadOnly(settings.configReadOnly);
                if (settings.httpPort > 0) {
                    properties.setPort(listener(settings, false), settings.httpPort);
                }
                if (settings.httpsPort > 0) {
                    properties.setPort(listener(settings, true), settings.httpsPort);
                }
                GlassFish glassfish = runtime.newGlassFish(properties);
                glassfish.start();
                awaitListeners(glassfish, settings);
                running = new HostedGlassFish(loader, runtime, glassfish, snapshot);
                started = true;
                return running;
            } catch (GlassFishException | RuntimeException e) {
                IOException didntStart = new IOException("GlassFish Embedded didn't start: " + e.getMessage(), e);
                failure = didntStart;
                throw didntStart;
            } catch (IOException | Error e) {
                failure = e;
                throw e;
            } finally {
                if (!started) {
                    rollBack(runtime, snapshot, loader, failure);
                }
                thread.setContextClassLoader(previous);
            }
        }
    }

    /**
     * Shut down what started, and restore the JVM, each step whatever the one
     * before throws. What a step throws is added to {@code failure}, which
     * the start throws, so it stays what the caller sees.
     */
    private static void rollBack(GlassFishRuntime runtime, JvmSnapshot snapshot, ClassLoader loader,
            Throwable failure) {
        if (runtime != null) {
            try {
                runtime.shutdown();
            } catch (Throwable e) {
                suppress(failure, e);
            }
        }
        try {
            snapshot.restore(loader);
        } catch (Throwable e) {
            suppress(failure, e);
        }
    }

    private static void suppress(Throwable failure, Throwable e) {
        if (failure != null && failure != e) {
            failure.addSuppressed(e);
        } else {
            LOG.log(DEBUG, "Rolling GlassFish Embedded's start back: " + e);
        }
    }

    /**
     * Fail unless {@code glassfish} says it started, and each port of
     * {@link Settings#awaitListeners} accepts a connection before one
     * deadline.
     */
    private static void awaitListeners(GlassFish glassfish, Settings settings) throws GlassFishException, IOException {
        if (settings.listenerTimeout == null) {
            return;
        }

        if (glassfish.getStatus() != GlassFish.Status.STARTED) {
            throw new IOException("GlassFish Embedded is " + glassfish.getStatus() + " after its start");
        }
        long deadline = System.nanoTime() + settings.listenerTimeout.toNanos();
        awaitListener(settings.httpPort, "HTTP", settings, deadline);
        awaitListener(settings.httpsPort, "HTTPS", settings, deadline);
    }

    private static void awaitListener(int port, String name, Settings settings, long deadline) throws IOException {
        if (port <= 0) {
            return;
        }

        while (!EmbeddedPorts.answers(port)) {
            if (System.nanoTime() - deadline >= 0) {
                throw new IOException("GlassFish Embedded says it started, but nothing accepts connections on its "
                        + name + " port " + port + " after " + settings.listenerTimeout.toSeconds() + " seconds. When "
                        + "a startup service failed, GlassFish logged why above, as NCLS-CORE-00019, \"Shutting down "
                        + "server due to startup exception\".");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for GlassFish Embedded's " + name + " port " + port,
                        e);
            }
        }
    }



    /**
     * The listener that gets the HTTPS port, with {@code secure}, or else the
     * HTTP port: the first of the {@link DomainXmlEditor#webListeners} of the
     * {@code domain.xml} GlassFish runs on, which, when it's the user's, may
     * name them as a distribution's {@code domain1} does, or else Embedded's
     * own name.
     */
    private static String listener(Settings settings, boolean secure) {
        Path domainXml = (settings.configFile != null) ? settings.configFile
                : (settings.instanceRoot != null) ? settings.instanceRoot.resolve("config").resolve("domain.xml")
                : null;
        if (domainXml != null && Files.isRegularFile(domainXml)) {
            try {
                List<String> listeners = DomainXmlEditor.webListeners(domainXml, secure);
                if (!listeners.isEmpty()) {
                    return listeners.get(0);
                }
            } catch (IOException e) {
                LOG.log(DEBUG, "Could not read the web listeners of " + domainXml + ": " + e.getMessage());
            }
        }
        return secure ? "https-listener" : "http-listener";
    }

    /** GlassFish itself, for what the methods here don't cover. */
    public GlassFish glassfish() {
        return glassfish;
    }

    /**
     * Deploy {@code archive}, with {@code options}, such as
     * {@code --libraries=a.jar}.
     *
     * @param name the application's name, or {@code null} for GlassFish's
     * @return the name GlassFish deployed it under
     */
    public String deploy(Path archive, String name, List<String> options) throws IOException {
        List<String> parameters = new ArrayList<>();
        if (name != null) {
            parameters.add("--name");
            parameters.add(name);
        }
        parameters.addAll(options);
        ClassLoader previous = useLoader();
        try {
            return glassfish.getDeployer().deploy(archive.toUri(), parameters.toArray(String[]::new));
        } catch (GlassFishException e) {
            throw new IOException("Deploying " + archive.getFileName() + " failed: " + e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    public void undeploy(String name) throws IOException {
        ClassLoader previous = useLoader();
        try {
            glassfish.getDeployer().undeploy(name);
        } catch (GlassFishException e) {
            throw new IOException("Undeploying " + name + " failed: " + e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    /**
     * Run the {@code asadmin} command {@code command} with {@code args}.
     *
     * @return its output
     * @throws IOException if it fails
     */
    public String run(String command, String... args) throws IOException {
        ClassLoader previous = useLoader();
        try {
            CommandResult result = glassfish.getCommandRunner().run(command, args);
            String output = (result.getOutput() == null) ? "" : result.getOutput();
            if (result.getExitStatus() == CommandResult.ExitStatus.FAILURE) {
                Throwable cause = result.getFailureCause();
                throw new IOException(command + " failed: " + output.trim()
                        + ((cause == null) ? "" : " (" + cause + ")"), cause);
            }
            if (result.getExitStatus() == CommandResult.ExitStatus.WARNING) {
                LOG.log(WARNING, command + ": " + output.trim());
            }
            return output;
        } catch (GlassFishException e) {
            throw new IOException(command + " failed: " + e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    /** The context roots of the WAR deployed as {@code name}. */
    public List<String> contextRoots(String name) throws IOException {
        return EmbeddedStartup.contextRootsIn(run("get", "applications.application." + name + ".context-root"), name);
    }

    /**
     * The servlets of the application deployed as {@code name}, by each web
     * module's context root, starting with {@code /}, as GlassFish lists
     * them: for a WAR, with one {@code list-sub-components}; for an EAR, with
     * one that gives its web modules' context roots, and one per module.
     *
     * @param war whether the application is a WAR
     * @param webModules an EAR's web modules, by URI, each with the context
     *        root its descriptor gives, for when GlassFish doesn't say;
     *        empty for other archives
     */
    public Map<String, List<String>> servlets(String name, boolean war, Map<String, String> webModules)
            throws IOException {
        Map<String, List<String>> servlets = new LinkedHashMap<>();
        if (war) {
            List<String> contextRoots = contextRoots(name);
            servlets.put(contextRoots.isEmpty() ? "/" : EmbeddedStartup.rooted(contextRoots.get(0)),
                    EmbeddedStartup.servletsIn(run("list-sub-components", name)));
        } else if (!webModules.isEmpty()) {
            Map<String, String> reported = EmbeddedStartup.webModulesIn(run("list-sub-components", name));
            for (Map.Entry<String, String> module : webModules.entrySet()) {
                servlets.put(reported.getOrDefault(module.getKey(), EmbeddedStartup.rooted(module.getValue())),
                        EmbeddedStartup.servletsIn(run("list-sub-components", "--appname=" + name,
                                module.getKey())));
            }
        }

        return servlets;
    }

    /**
     * Stop GlassFish, dispose of it, and shut its runtime down, then put the
     * JVM's system properties and TLS defaults back as they were before it
     * started. A second call does nothing.
     */
    @Override
    public void close() {
        synchronized (HostedGlassFish.class) {
            if (closed) {
                return;
            }

            closed = true;
            ClassLoader previous = useLoader();
            try {
                // Each step on its own, as GlassFish's own shutdown hook may have taken some meanwhile.
                try {
                    glassfish.stop();
                } catch (GlassFishException | RuntimeException | LinkageError e) {
                    LOG.log(DEBUG, "Stopping GlassFish Embedded: " + e.getMessage());
                }
                try {
                    glassfish.dispose();
                } catch (GlassFishException | RuntimeException | LinkageError e) {
                    LOG.log(DEBUG, "Disposing of GlassFish Embedded: " + e.getMessage());
                }
                shutDown(runtime);
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
                try {
                    snapshot.restore(loader);
                } finally {
                    running = null;
                }
            }
        }
    }

    private static void shutDown(GlassFishRuntime runtime) {
        try {
            runtime.shutdown();
        } catch (GlassFishException | RuntimeException | LinkageError e) {
            LOG.log(DEBUG, "Shutting GlassFish Embedded's runtime down: " + e.getMessage());
        }
    }

    /** Make GlassFish's class loader the thread's context class loader, and return the one it replaces. */
    private ClassLoader useLoader() {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        return previous;
    }
}
