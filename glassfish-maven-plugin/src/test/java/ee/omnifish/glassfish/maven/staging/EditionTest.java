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
package ee.omnifish.glassfish.maven.staging;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class EditionTest {

    @Test
    void eachEditionResolvesItsArtifact() {
        assertThat(Edition.FULL.distribution("8.0.5", null, false).toGav(),
                equalTo("org.glassfish.main.distributions:glassfish:8.0.5:zip"));
        assertThat(Edition.WEB.distribution("8.0.5", null, false).toGav(),
                equalTo("org.glassfish.main.distributions:web:8.0.5:zip"));
        assertThat(Edition.EMBEDDED.distribution("8.0.5", null, false).toGav(),
                equalTo("org.glassfish.main.extras:glassfish-embedded-all:8.0.5"));
        assertThat(Edition.EMBEDDED_WEB.distribution("8.0.5", null, false).toGav(),
                equalTo("org.glassfish.main.extras:glassfish-embedded-web:8.0.5"));
    }

    /** Overlays replace modules, which only a ZIP has; the Embedded JARs nest none. */
    @Test
    void anOverlaidEmbeddedEditionResolvesItsZip() {
        assertThat(Edition.EMBEDDED.distribution("8.0.5", null, true).toGav(),
                equalTo("org.glassfish.main.distributions:glassfish:8.0.5:zip"));
        assertThat(Edition.EMBEDDED_WEB.distribution("8.0.5", null, true).toGav(),
                equalTo("org.glassfish.main.distributions:web:8.0.5:zip"));
        assertThat(Edition.WEB.distribution("8.0.5", null, true).toGav(),
                equalTo("org.glassfish.main.distributions:web:8.0.5:zip"));
    }

    @Test
    void aVersionOnlyDistributionOverridesTheVersion() {
        DistributionCoord distribution = new DistributionCoord();
        distribution.set("9.0.0-M4");

        assertThat(Edition.EMBEDDED.distribution("8.0.5", distribution, false).toGav(),
                equalTo("org.glassfish.main.extras:glassfish-embedded-all:9.0.0-M4"));
    }

    /** Explicit coordinates win, also when they're the Full ZIP's own, which a version alone defaults to. */
    @Test
    void aDistributionWithCoordinatesIsUsedAsItIs() {
        DistributionCoord full = new DistributionCoord();
        full.set("org.glassfish.main.distributions:glassfish:8.0.5:zip");
        DistributionCoord nested = new DistributionCoord();
        nested.setArtifactId("glassfish");
        nested.setVersion("8.0.5");

        assertThat(Edition.WEB.distribution("9.0.0", full, false), sameInstance(full));
        assertThat(Edition.WEB.distribution("9.0.0", nested, false), sameInstance(nested));
    }

    /** A URL wins over the version, as in {@code <url>${glassfish.url}</url>} next to {@code <version>}. */
    @Test
    void aUrlIsUsedAsItIs() {
        DistributionCoord zip = url("https://download.eclipse.org/ee4j/glassfish/glassfish-8.0.6-SNAPSHOT-nightly.zip");
        DistributionCoord jar = url("https://repo1.maven.org/maven2/org/glassfish/main/extras/glassfish-embedded-all/"
                + "9.0.0-M4/glassfish-embedded-all-9.0.0-M4.jar");
        DistributionCoord typed = url("https://example.org/download?id=123");
        typed.setType("jar");

        assertThat(Edition.FULL.distribution("8.0.5", zip, false), sameInstance(zip));
        assertThat(Edition.EMBEDDED.distribution("8.0.5", zip, true), sameInstance(zip));
        assertThat(Edition.EMBEDDED.distribution(null, jar, false), sameInstance(jar));
        assertThat(Edition.EMBEDDED_WEB.distribution(null, typed, false), sameInstance(typed));
    }

    /** A URL with coordinates fails, whichever element comes first. */
    @Test
    void aUrlWithCoordinatesFails() {
        DistributionCoord versionFirst = new DistributionCoord();
        versionFirst.setVersion("8.0.5");
        versionFirst.setUrl("https://example.org/glassfish.zip");
        DistributionCoord urlFirst = url("https://example.org/glassfish.zip");
        urlFirst.setGroupId("org.example");
        DistributionCoord classified = url("https://example.org/glassfish.zip");
        classified.setClassifier("linux");
        DistributionCoord text = new DistributionCoord();
        text.set("org.example:server:1.0");
        text.setUrl("https://example.org/glassfish.zip");

        for (DistributionCoord distribution : new DistributionCoord[] {versionFirst, urlFirst, classified, text}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> Edition.FULL.distribution("8.0.5", distribution, false));
            assertThat(e.getMessage(), containsString("<distribution> takes a <url> or coordinates"));
        }
    }

    @Test
    void aUrlOfAnotherSchemeFails() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Edition.FULL.distribution(null, url("ftp://example.org/glassfish.zip"), false));

        assertThat(e.getMessage(), equalTo("<distribution> takes an http, https or file <url>, not "
                + "ftp://example.org/glassfish.zip"));
    }

    /** What Maven injects for a {@code <distribution>} that isn't configured, as it has a {@code -D} property. */
    @Test
    void anEmptyDistributionLeavesTheVersion() {
        assertThat(Edition.FULL.distribution("8.0.5", new DistributionCoord(), false).toGav(),
                equalTo("org.glassfish.main.distributions:glassfish:8.0.5:zip"));
    }

    @Test
    void withoutAVersionThereIsNoArtifact() {
        assertThat(Edition.FULL.distribution(null, null, false), nullValue());
        assertThat(Edition.EMBEDDED.distribution(" ", new DistributionCoord(), false), nullValue());
    }

    @Test
    void editionsAreNamedAsTheParameterSpellsThem() {
        assertThat(Edition.of("embedded-web"), is(Edition.EMBEDDED_WEB));
        assertThat(Edition.of(" Full "), is(Edition.FULL));
        assertThat(Edition.EMBEDDED.isEmbedded(), is(true));
        assertThat(Edition.WEB.isEmbedded(), is(false));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Edition.of("micro"));
        assertThat(e.getMessage(), containsString("full, web, embedded or embedded-web, not 'micro'"));
    }

    /** Only GlassFish Embedded runs a JAR, so without an {@code <edition>}, a JAR implies it. */
    @Test
    void withoutAnEditionAJarDistributionIsEmbedded() {
        DistributionCoord jarUrl = url("https://repo1.maven.org/maven2/org/glassfish/main/extras/"
                + "glassfish-embedded-all/9.0.0-M4/glassfish-embedded-all-9.0.0-M4.jar");
        DistributionCoord jarCoordinates = new DistributionCoord();
        jarCoordinates.set("org.glassfish.main.extras:glassfish-embedded-web:8.0.5:jar");
        DistributionCoord typedUrl = url("https://example.org/download?id=123");
        typedUrl.setType("jar");

        assertThat(Edition.of(null, jarUrl), is(Edition.EMBEDDED));
        assertThat(Edition.of(" ", jarCoordinates), is(Edition.EMBEDDED));
        assertThat(Edition.of(null, typedUrl), is(Edition.EMBEDDED));
    }

    @Test
    void withoutAnEditionAnythingElseIsFull() {
        DistributionCoord version = new DistributionCoord();
        version.set("9.0.0-M4");

        assertThat(Edition.of(null, null), is(Edition.FULL));
        assertThat(Edition.of(null, new DistributionCoord()), is(Edition.FULL));
        assertThat(Edition.of(null, version), is(Edition.FULL));
        assertThat(Edition.of("", url("https://download.eclipse.org/ee4j/glassfish/"
                + "glassfish-8.0.6-SNAPSHOT-nightly.zip")), is(Edition.FULL));
    }

    /** A JAR runs an explicit edition on GlassFish Embedded, as {@code embedded} or {@code embedded-web}. */
    @Test
    void aJarRunsAnExplicitEditionOnGlassFishEmbedded() {
        DistributionCoord jarUrl = url("https://example.org/glassfish-embedded-all.jar");
        DistributionCoord jarCoordinates = new DistributionCoord();
        jarCoordinates.set("org.glassfish.main.extras:glassfish-embedded-web:8.0.5:jar");

        assertThat(Edition.of("full", jarUrl), is(Edition.EMBEDDED));
        assertThat(Edition.of(" Web ", jarUrl), is(Edition.EMBEDDED_WEB));
        assertThat(Edition.of("web", jarCoordinates), is(Edition.EMBEDDED_WEB));
        assertThat(Edition.of("embedded", jarUrl), is(Edition.EMBEDDED));
        assertThat(Edition.of("embedded-web", jarUrl), is(Edition.EMBEDDED_WEB));
    }

    /** Anything but a JAR leaves an explicit edition as it is. */
    @Test
    void anExplicitEditionWinsOverAnythingElse() {
        DistributionCoord zipUrl = url("https://download.eclipse.org/ee4j/glassfish/glassfish-8.0.6-SNAPSHOT-nightly.zip");
        DistributionCoord version = new DistributionCoord();
        version.set("9.0.0-M4");

        assertThat(Edition.of("web", zipUrl), is(Edition.WEB));
        assertThat(Edition.of("web", version), is(Edition.WEB));
        assertThat(Edition.of("web", null), is(Edition.WEB));
        assertThat(Edition.of("embedded-web", zipUrl), is(Edition.EMBEDDED_WEB));
    }

    private static DistributionCoord url(String url) {
        DistributionCoord distribution = new DistributionCoord();
        distribution.setUrl(url);
        return distribution;
    }
}
