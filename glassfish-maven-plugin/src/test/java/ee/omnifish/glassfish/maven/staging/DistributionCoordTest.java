/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.maven.staging;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DistributionCoordTest {

    private static final String NIGHTLY =
            "https://download.eclipse.org/ee4j/glassfish/glassfish-8.0.6-SNAPSHOT-nightly.zip";

    private static final String EMBEDDED_JAR = "https://repo1.maven.org/maven2/org/glassfish/main/extras/"
            + "glassfish-embedded-all/9.0.0-M4/glassfish-embedded-all-9.0.0-M4.jar";

    @Test
    void versionOnlyResolvesToEclipseGlassFishZip() {
        DistributionCoord dist = new DistributionCoord();
        dist.setVersion("9.0.0");

        assertThat(dist.toGav(), equalTo("org.glassfish.main.distributions:glassfish:9.0.0:zip"));
    }

    @Test
    void explicitCoordinatesWin() {
        DistributionCoord dist = new DistributionCoord();
        dist.setGroupId("fish.payara.distributions");
        dist.setArtifactId("payara");
        dist.setVersion("6.2025.1");
        dist.setType("jar");

        assertThat(dist.toGav(), equalTo("fish.payara.distributions:payara:6.2025.1"));
    }

    @Test
    void blankValuesFallBackToDefaults() {
        DistributionCoord dist = new DistributionCoord(" ", "", "9.0.0", "", null);

        assertThat(dist.toGav(), equalTo("org.glassfish.main.distributions:glassfish:9.0.0:zip"));
    }

    @Test
    void overlaysKeepJarDefault() {
        assertThat(new OverlayCoord().getType(), equalTo("jar"));
    }

    @Test
    void textFormTakesBareVersion() {
        DistributionCoord dist = new DistributionCoord();
        dist.set(" 9.0.0 ");

        assertThat(dist.toGav(), equalTo("org.glassfish.main.distributions:glassfish:9.0.0:zip"));
    }

    @Test
    void textFormTakesFullCoordinates() {
        DistributionCoord payara = new DistributionCoord();
        payara.set("fish.payara.distributions:payara:6.2025.1");
        DistributionCoord classified = new DistributionCoord();
        classified.set("org.example:server:1.0:tar.gz:linux");

        assertThat(payara.toGav(), equalTo("fish.payara.distributions:payara:6.2025.1:zip"));
        assertThat(classified.toGav(), equalTo("org.example:server:1.0:tar.gz:linux"));
    }

    @Test
    void textFormRejectsPartialCoordinates() {
        assertThrows(IllegalArgumentException.class, () -> new DistributionCoord().set("org.example:server"));
    }

    @Test
    void onlyGivenCoordinatesCount() {
        DistributionCoord versionOnly = new DistributionCoord();
        versionOnly.set("9.0.0");
        DistributionCoord text = new DistributionCoord();
        text.set("org.glassfish.main.distributions:glassfish:9.0.0");
        DistributionCoord nested = new DistributionCoord();
        nested.setType("zip");
        DistributionCoord classified = new DistributionCoord();
        classified.setClassifier("linux");
        DistributionCoord blanks = new DistributionCoord(" ", "", "9.0.0", null, "");

        assertThat(new DistributionCoord().hasCoordinates(), equalTo(false));
        assertThat(versionOnly.hasCoordinates(), equalTo(false));
        assertThat(text.hasCoordinates(), equalTo(true));
        assertThat(nested.hasCoordinates(), equalTo(true));
        assertThat(classified.hasCoordinates(), equalTo(true));
        assertThat(blanks.hasCoordinates(), equalTo(false));
    }

    @Test
    void aUrlIsTheDistribution() {
        DistributionCoord dist = new DistributionCoord();
        dist.setUrl(" " + NIGHTLY + " ");

        assertThat(dist.hasUrl(), equalTo(true));
        assertThat(dist.getUrl(), equalTo(NIGHTLY));
        assertThat(dist.toGav(), equalTo(NIGHTLY));
        assertThat(dist.getType(), equalTo("zip"));
        assertThat(dist.fileName(), equalTo("glassfish-8.0.6-SNAPSHOT-nightly.zip"));
        assertThat(dist.isEmpty(), equalTo(false));
    }

    /** So {@code <url>${glassfish.url}</url>} with the property empty leaves the version to say what's staged. */
    @Test
    void aBlankUrlIsLeftOut() {
        DistributionCoord dist = new DistributionCoord();
        dist.setUrl(" ");

        assertThat(dist.hasUrl(), equalTo(false));
        assertThat(dist.isEmpty(), equalTo(true));
    }

    @Test
    void aUrlsFileNameTellsAJarFromAZip() {
        assertThat(url(EMBEDDED_JAR).getType(), equalTo("jar"));
        assertThat(url(EMBEDDED_JAR).fileName(), equalTo("glassfish-embedded-all-9.0.0-M4.jar"));
        assertThat(url("file:/builds/GLASSFISH.JAR").getType(), equalTo("jar"));
        assertThat(url("https://example.org/download?id=123").getType(), equalTo("zip"));
        assertThat(url("https://example.org/download?id=123").fileName(), equalTo("download"));
        assertThat(url("https://example.org/").fileName(), equalTo("distribution"));
        assertThat(url("https://example.org/glassfish%20nightly.zip").fileName(), equalTo("glassfish_nightly.zip"));
    }

    @Test
    void aGivenTypeWinsOverTheFileNameInEitherOrder() {
        DistributionCoord typeFirst = new DistributionCoord();
        typeFirst.setType("jar");
        typeFirst.setUrl("https://example.org/download?id=123");
        DistributionCoord urlFirst = url(EMBEDDED_JAR);
        urlFirst.setType("zip");

        assertThat(typeFirst.getType(), equalTo("jar"));
        assertThat(urlFirst.getType(), equalTo("zip"));
    }

    @Test
    void textFormTakesAUrl() {
        DistributionCoord https = new DistributionCoord();
        https.set(" " + NIGHTLY);
        DistributionCoord file = new DistributionCoord();
        file.set("file:/builds/glassfish.zip");

        assertThat(https.getUrl(), equalTo(NIGHTLY));
        assertThat(https.getVersion(), equalTo(null));
        assertThat(file.getUrl(), equalTo("file:/builds/glassfish.zip"));
    }

    @Test
    void onlyDefaultsCountAsEmpty() {
        DistributionCoord versioned = new DistributionCoord();
        versioned.setVersion("9.0.0");
        DistributionCoord payaraWithoutVersion = new DistributionCoord();
        payaraWithoutVersion.setGroupId("fish.payara.distributions");

        assertThat(new DistributionCoord().isEmpty(), equalTo(true));
        assertThat(versioned.isEmpty(), equalTo(false));
        assertThat(payaraWithoutVersion.isEmpty(), equalTo(false));
    }

    private static DistributionCoord url(String url) {
        DistributionCoord dist = new DistributionCoord();
        dist.setUrl(url);
        return dist;
    }
}
