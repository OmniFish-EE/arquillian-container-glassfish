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
package ee.omnifish.arquillian.container.glassfish.pool.mojo;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ee.omnifish.arquillian.container.glassfish.pool.PoolBootstrap;
import ee.omnifish.arquillian.container.glassfish.pool.PoolConfig;
import ee.omnifish.glassfish.maven.staging.DistributionCoord;
import ee.omnifish.glassfish.maven.staging.Edition;

import static ee.omnifish.glassfish.maven.LifecycleSupport.bind;
import static ee.omnifish.glassfish.maven.LifecycleSupport.forwardProperties;
import static ee.omnifish.glassfish.maven.LifecycleSupport.forwardServerLogColor;
import static java.util.regex.Matcher.quoteReplacement;

/**
 * Binds {@code up} for every project that declares this plugin with
 * {@code <extensions>true</extensions>}, so the consumer pom needs no
 * {@code <executions>} block, and stops the pool once the build is done.
 * With {@code multiModule} off, it binds {@code down} instead.
 *
 * <p>A {@code lifecycle-mappings}/{@code LifecycleMapping} component could only
 * contribute bindings for a custom packaging type, which would force users off
 * {@code jar}/{@code war}. A lifecycle participant instead adds the
 * executions to the already-built project model, before Maven computes the
 * build plan. They carry no phase, so each goal lands on its mojo's
 * {@code defaultPhase} ({@code pre-}/{@code post-integration-test}).
 *
 * <p>Goals the user already binds in an explicit execution are left alone, so
 * existing poms that keep their {@code <executions>} block don't run a goal
 * twice. Registered via {@code META-INF/plexus/components.xml}; Maven only
 * loads it when the plugin is declared as an extension.
 *
 * <p>It also forwards the pool layout to the test JVMs: failsafe passes on
 * {@code -D} user properties and its own {@code systemPropertyVariables}, but
 * not project properties. So each of {@link UpMojo#FORWARDED_PROPERTIES} is
 * added to failsafe's {@code systemPropertyVariables} as a {@code ${...}}
 * reference, which Maven resolves when failsafe runs, after {@code up} has
 * published the values. A reference {@code up} never published (e.g.
 * {@code -Dgf.pool.skip}) resolves to an empty string, which the test-JVM side
 * treats as unset. Entries the user already configures are left alone.
 *
 * <p>With {@code multiModule}, the default, all modules share one pool, so it
 * doesn't bind {@code down}, which would stop the pool after the first
 * module's tests. Instead it stops the pools {@code up} started once the
 * whole build is done, in {@link #afterSessionEnd}, also in a single-module
 * build.
 *
 * <p>When the test JVMs host GlassFish Embedded themselves, with
 * {@code <embeddedMode>in-process</embeddedMode>} on an Embedded
 * {@code <edition>}, it also gives failsafe what they need for that:
 * GlassFish's module options in its {@code argLine}, which {@code up} sets.
 * GlassFish loads from the stage directory, in a class loader of its own, so
 * the test class path keeps the tests' own libraries.
 *
 * <p>Binding and forwarding are shared with {@code glassfish-maven-plugin};
 * see {@link ee.omnifish.glassfish.maven.LifecycleSupport}.
 */
public class PoolLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    static final String GROUP_ID = "ee.omnifish.arquillian";
    static final String ARTIFACT_ID = "glassfish-pool-maven-plugin";
    static final String FAILSAFE_KEY = "org.apache.maven.plugins:maven-failsafe-plugin";
    static final String GOAL_PREFIX = "glassfish-pool";
    static final String DEBUG_PROPERTY = "glassfish.debug";
    static final String EDITION_PROPERTY = "gf.pool.edition";
    static final String DISTRIBUTION_PROPERTY = "gf.pool.distribution";
    static final String EMBEDDED_MODE_PROPERTY = "gf.pool.embeddedMode";

    private static final Logger LOG = LoggerFactory.getLogger(PoolLifecycleParticipant.class);

    /** A {@code ${name}} in a setting, as Maven resolves when a goal runs. */
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([^}]+)\\}");

    /**
     * The pools {@code up} started with {@code multiModule} in this JVM, by
     * directory. All modules share one pool, so in practice it holds one.
     */
    private static final Map<Path, PoolConfig> SHARED_POOLS = new LinkedHashMap<>();

    /**
     * Stop the pool {@code config} describes once the build is done. Called
     * by {@code up} with {@code multiModule}. Maven loads a plugin that is an
     * extension, its mojos and this participant, from one class realm, so
     * they share {@link #SHARED_POOLS}.
     */
    static void stopAfterBuild(PoolConfig config) {
        synchronized (SHARED_POOLS) {
            SHARED_POOLS.put(config.poolDir().toAbsolutePath().normalize(), config);
        }
    }

    @Override
    public void afterProjectsRead(MavenSession session) {
        for (MavenProject project : session.getProjects()) {
            Plugin plugin = project.getPlugin(GROUP_ID + ":" + ARTIFACT_ID);
            if (plugin != null) {
                // First, so that a URL under it counts for in-process, as it does for up.
                publishRootDirectory(project, session);
                Properties properties = properties(project, session);
                boolean inProcess = isInProcess(plugin, properties);
                if (!inProcess) {
                    debugRun(project, session.getGoals());
                }
                bindGoals(plugin, properties);
                Plugin failsafe = project.getPlugin(FAILSAFE_KEY);
                if (failsafe != null) {
                    forwardPoolProperties(failsafe);
                    forwardServerLogColor(project, failsafe);
                    if (inProcess) {
                        hostInTestJvms(project, failsafe);
                    }
                }
            }
        }
    }

    /**
     * Publish the directory of the pool's root project as
     * {@value PoolRoot#PROPERTY}, for paths relative to it in the plugin's
     * configuration, such as {@code ${gf.pool.rootDirectory}/certs/idp.pem}:
     * Maven resolves such a reference when a goal runs, after this. Unlike
     * {@code ${maven.multiModuleProjectDirectory}} without a {@code .mvn}
     * directory, it's the same when Maven runs in a module. A value the
     * user sets is left alone. Package-private for unit tests.
     */
    static void publishRootDirectory(MavenProject project, MavenSession session) {
        MavenProject root = PoolRoot.of(project, session);
        if (root != null && root.getBasedir() != null) {
            project.getProperties().putIfAbsent(PoolRoot.PROPERTY, root.getBasedir().getAbsolutePath());
        }
    }

    /**
     * With {@code glassfish-pool:run} among the build's goals, start slots
     * with a debugger: the ones an {@code up} starts in the {@code package}
     * the run forks, before the run itself does anything, and the one the
     * pool grows for the run. A {@code glassfish.debug} set elsewhere wins:
     * in the pom, or with {@code -D}, which Maven reads before a project's
     * properties. Package-private for unit tests.
     */
    static void debugRun(MavenProject project, List<String> goals) {
        if (goals.stream().anyMatch(PoolLifecycleParticipant::isRunGoal)) {
            project.getProperties().putIfAbsent(DEBUG_PROPERTY, "true");
        }
    }

    /**
     * Whether {@code goal}, as Maven takes it from the command line, is
     * {@code glassfish-pool:run}: by its prefix, or by the plugin's
     * coordinates, with or without a version or an execution id.
     */
    static boolean isRunGoal(String goal) {
        String withoutId = goal.replaceFirst("@.*$", "");
        return withoutId.equals(GOAL_PREFIX + ":run")
                || (withoutId.startsWith(GROUP_ID + ":" + ARTIFACT_ID + ":") && withoutId.endsWith(":run"));
    }

    /**
     * Stop the pools {@code up} started with {@code multiModule}, now that
     * all modules are done with them. A slot that keeps running fails the
     * build, as it does in {@code down}.
     */
    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        List<PoolConfig> pools;
        synchronized (SHARED_POOLS) {
            pools = new ArrayList<>(SHARED_POOLS.values());
            SHARED_POOLS.clear();
        }

        // All modules share one pool, so in practice this loops once.
        IllegalStateException stillRunning = null;
        for (PoolConfig pool : pools) {
            LOG.info("Stopping the pool at {}", pool.poolDir());
            try {
                // A slot a run in another terminal holds keeps running, until that run ends.
                PoolBootstrap.downAfterBuild(pool);
            } catch (IllegalStateException e) {
                LOG.error(e.getMessage());
                stillRunning = e;
            }
        }
        if (stillRunning != null) {
            throw new MavenExecutionException(stillRunning.getMessage(), stillRunning);
        }
    }

    /**
     * Bind {@code up}, and {@code down} unless all modules share the pool.
     * Package-private for unit tests.
     *
     * @param properties what a mojo's {@code property} resolves against
     */
    static void bindGoals(Plugin plugin, Properties properties) {
        bind(plugin, "pool-up", "up");
        if (!isMultiModule(plugin, properties)) {
            bind(plugin, "pool-down", "down");
        }
    }

    /**
     * What a mojo's {@code property} resolves against, in Maven's order:
     * {@code -D} values win over system properties, which win over the
     * pom's {@code <properties>}.
     */
    private static Properties properties(MavenProject project, MavenSession session) {
        Properties properties = new Properties();
        properties.putAll(project.getProperties());
        properties.putAll(session.getSystemProperties());
        properties.putAll(session.getUserProperties());
        return properties;
    }

    /**
     * Whether the plugin-level configuration sets {@code multiModule}, or
     * else the {@code gf.pool.multiModule} property does, as for the mojos.
     * The project model is interpolated by now, so a property reference in
     * the configuration works too. Unset, it's {@code true}, the mojos'
     * default, and so is a reference to a property that isn't defined, which
     * the mojos replace with their default.
     */
    private static boolean isMultiModule(Plugin plugin, Properties properties) {
        Xpp3Dom configuration = (Xpp3Dom) plugin.getConfiguration();
        Xpp3Dom multiModule = (configuration == null) ? null : configuration.getChild("multiModule");
        String value = (multiModule != null)
                ? multiModule.getValue()
                : properties.getProperty(AbstractPoolMojo.MULTI_MODULE_PROPERTY);
        if (value == null || value.isBlank() || value.contains("${")) {
            return true;
        }

        return Boolean.parseBoolean(value);
    }

    /**
     * Add a {@code ${key}} reference for each published pool property to the
     * failsafe plugin's {@code systemPropertyVariables}. Package-private for
     * unit tests.
     */
    static void forwardPoolProperties(Plugin failsafe) {
        forwardProperties(failsafe, UpMojo.FORWARDED_PROPERTIES);
    }

    /**
     * Whether the test JVMs host the pool's GlassFish Embedded: the plugin's
     * configuration, or else the properties, give an Embedded
     * {@code <edition>}, or a JAR {@code <distribution>}, and
     * {@code <embeddedMode>in-process</embeddedMode>}. A reference to
     * {@value PoolRoot#PROPERTY} in them counts, as it does for {@code up}.
     * Package-private for unit tests.
     */
    static boolean isInProcess(Plugin plugin, Properties properties) {
        String mode = setting(plugin, "embeddedMode", properties, EMBEDDED_MODE_PROPERTY);
        if (mode == null) {
            return false;
        }

        try {
            String edition = setting(plugin, "edition", properties, EDITION_PROPERTY);
            return Edition.of(edition, distribution(plugin, properties)).isEmbedded()
                    && AbstractStagingPoolMojo.IN_PROCESS.equals(mode.trim().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            // up says what's wrong with it.
            return false;
        }
    }

    /**
     * The plugin-level {@code <distribution>}, as a URL or coordinates, or its
     * text form, or else its property; {@code null} when neither has one.
     */
    private static DistributionCoord distribution(Plugin plugin, Properties properties) {
        Xpp3Dom configuration = (Xpp3Dom) plugin.getConfiguration();
        Xpp3Dom element = (configuration == null) ? null : configuration.getChild("distribution");
        DistributionCoord distribution = new DistributionCoord();
        if (element != null && element.getChildCount() > 0) {
            distribution.setUrl(child(element, "url", properties));
            distribution.setGroupId(child(element, "groupId", properties));
            distribution.setArtifactId(child(element, "artifactId", properties));
            distribution.setType(child(element, "type", properties));
            distribution.setClassifier(child(element, "classifier", properties));
            return distribution;
        }
        String text = setting(plugin, "distribution", properties, DISTRIBUTION_PROPERTY);
        if (text == null) {
            return null;
        }

        distribution.set(text);
        return distribution;
    }

    /** The text of {@code element}'s child {@code name}, or {@code null}, as {@link #setting} treats it. */
    private static String child(Xpp3Dom element, String name, Properties properties) {
        Xpp3Dom child = element.getChild(name);
        return resolved((child == null) ? null : child.getValue(), properties);
    }

    /** A setting of the plugin-level configuration, or else its property; {@code null} when neither has one. */
    private static String setting(Plugin plugin, String name, Properties properties, String property) {
        Xpp3Dom configuration = (Xpp3Dom) plugin.getConfiguration();
        Xpp3Dom child = (configuration == null) ? null : configuration.getChild(name);
        return resolved((child != null) ? child.getValue() : properties.getProperty(property), properties);
    }

    /**
     * {@code value} with each {@code ${name}} that {@code properties} define
     * replaced, as Maven does when a goal runs; {@code null} when it's blank,
     * or refers to a property they don't define. Maven interpolated the model
     * before this, so a reference that's left is to a property published
     * since, as {@value PoolRoot#PROPERTY}, or to one that isn't defined.
     */
    private static String resolved(String value, Properties properties) {
        if (value == null) {
            return null;
        }

        Matcher reference = REFERENCE.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (reference.find()) {
            String replacement = properties.getProperty(reference.group(1));
            if (replacement == null) {
                return null;
            }
            reference.appendReplacement(resolved, quoteReplacement(replacement));
        }
        reference.appendTail(resolved);

        return resolved.toString().isBlank() ? null : resolved.toString();
    }

    /**
     * Give failsafe what test JVMs that host GlassFish need, in the plugin's
     * configuration and each execution's: the module options at the end of
     * the {@code argLine}, as {@code @{...}}, which failsafe replaces when it
     * forks, after {@code up}. Without an {@code argLine} of its own,
     * failsafe's takes the {@code argLine} property, as jacoco and
     * {@code -DargLine} set it. The properties default to empty, as
     * {@code @{...}} stays as it is when unset.
     * Package-private for unit tests.
     */
    static void hostInTestJvms(MavenProject project, Plugin failsafe) {
        Properties properties = project.getProperties();
        properties.putIfAbsent(UpMojo.EMBEDDED_JVM_OPTIONS, "");
        failsafe.setConfiguration(withHosting((Xpp3Dom) failsafe.getConfiguration(), properties));
        for (PluginExecution execution : failsafe.getExecutions()) {
            execution.setConfiguration(withHosting((Xpp3Dom) execution.getConfiguration(), properties));
        }
    }

    private static Xpp3Dom withHosting(Xpp3Dom configuration, Properties properties) {
        if (configuration == null) {
            configuration = new Xpp3Dom("configuration");
        }
        String options = "@{" + UpMojo.EMBEDDED_JVM_OPTIONS + "}";
        Xpp3Dom argLine = configuration.getChild("argLine");
        if (argLine == null) {
            argLine = new Xpp3Dom("argLine");
            argLine.setValue("${argLine} " + options);
            configuration.addChild(argLine);
            properties.putIfAbsent("argLine", "");
        } else if (argLine.getValue() == null || argLine.getValue().isBlank()) {
            argLine.setValue(options);
        } else if (!argLine.getValue().contains(options)) {
            argLine.setValue(argLine.getValue().trim() + " " + options);
        }
        return configuration;
    }
}
