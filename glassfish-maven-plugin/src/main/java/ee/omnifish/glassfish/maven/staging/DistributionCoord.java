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

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The {@code <distribution>} coordinate: an {@link ArtifactCoord} whose
 * {@code groupId}, {@code artifactId} and {@code type} default to the
 * canonical Eclipse GlassFish distribution zip, so a vanilla setup only has
 * to declare {@code <version>}. Or, instead of coordinates, a {@code <url>}
 * to download the distribution from: a ZIP, or a GlassFish Embedded JAR.
 *
 * <p>The defaults live on the bean rather than being applied after injection
 * because {@link ArtifactCoord} already defaults {@code type} to {@code jar}
 * (right for overlays), which would be indistinguishable from an explicit
 * {@code <type>jar</type>} once Plexus is done. Setters treat a blank value as
 * "not set", so {@code <groupId></groupId>} or an unresolved-to-empty property
 * falls back to the default instead of producing an unresolvable GAV, and
 * {@code <url>${glassfish.url}</url>} with an empty property leaves the URL
 * out.
 *
 * <p>JavaBean for Plexus injection (nested {@code <distribution>} block), plus
 * {@link #set(String)} for the one-line text form.
 */
public class DistributionCoord extends ArtifactCoord {

    public static final String DEFAULT_GROUP_ID = "org.glassfish.main.distributions";
    public static final String DEFAULT_ARTIFACT_ID = "glassfish";
    public static final String DEFAULT_TYPE = "zip";

    /** The schemes a {@code <url>} takes. */
    private static final List<String> URL_SCHEMES = List.of("http", "https", "file");

    /** A scheme and a slash, which a version or a GAV never has. */
    private static final Pattern URL_TEXT = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:/.*");

    /** The file name of a URL whose path has none. */
    private static final String UNNAMED = "distribution";

    /** Whether a groupId, artifactId or classifier was given. */
    private boolean artifact;

    /** Whether a type was given. */
    private boolean typeGiven;

    private String url;

    public DistributionCoord() {
        setGroupId(null);
        setArtifactId(null);
        setType(null);
    }

    public DistributionCoord(String groupId, String artifactId, String version, String type, String classifier) {
        this();
        setGroupId(groupId);
        setArtifactId(artifactId);
        setVersion(version);
        setType(type);
        setClassifier(classifier);
    }

    @Override
    public void setGroupId(String groupId) {
        artifact |= !isBlank(groupId);
        super.setGroupId(orDefault(groupId, DEFAULT_GROUP_ID));
    }

    @Override
    public void setArtifactId(String artifactId) {
        artifact |= !isBlank(artifactId);
        super.setArtifactId(orDefault(artifactId, DEFAULT_ARTIFACT_ID));
    }

    @Override
    public void setType(String type) {
        typeGiven |= !isBlank(type);
        super.setType(orDefault(type, DEFAULT_TYPE));
    }

    @Override
    public void setClassifier(String classifier) {
        artifact |= !isBlank(classifier);
        super.setClassifier(classifier);
    }

    /**
     * The type: the one given, else, for a {@link #getUrl() URL}, {@code jar}
     * when its file name ends in {@code .jar}, as a GlassFish Embedded JAR's
     * does, and {@code zip} otherwise.
     */
    @Override
    public String getType() {
        if (url != null && !typeGiven) {
            return fileName().toLowerCase(Locale.ROOT).endsWith(".jar") ? "jar" : DEFAULT_TYPE;
        }

        return super.getType();
    }

    /** The URL to download the distribution from, or {@code null} for Maven coordinates. */
    public String getUrl() {
        return url;
    }

    /** Set the URL to download the distribution from; a blank one leaves it out. */
    public void setUrl(String url) {
        this.url = isBlank(url) ? null : url.trim();
    }

    /** Whether the distribution comes from a {@link #getUrl() URL}, rather than from Maven coordinates. */
    public boolean hasUrl() {
        return url != null;
    }

    /**
     * The last segment of the {@link #getUrl() URL}'s path, with what a file
     * name can't hold replaced, or {@code distribution} when the path has
     * none: what a download, or a staged GlassFish Embedded JAR, is called.
     */
    public String fileName() {
        String path;
        try {
            path = new URI(url).getPath();
        } catch (URISyntaxException e) {
            path = null;
        }
        String name = (path == null) ? "" : path.substring(path.lastIndexOf('/') + 1);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return (name.isEmpty() || name.chars().allMatch(c -> c == '.')) ? UNNAMED : name;
    }

    /**
     * Fail on a {@link #getUrl() URL} that comes with coordinates, which
     * would leave it unclear which one to use, or whose scheme isn't
     * {@code http}, {@code https} or {@code file}. A {@code <type>} may come
     * with it, for a URL whose file name doesn't tell. Called once Plexus has
     * set every field, so the order of the elements doesn't matter.
     *
     * @throws IllegalArgumentException for such a URL
     */
    public void checkUrl() {
        if (url == null) {
            return;
        }

        if (artifact || !isBlank(getVersion())) {
            throw new IllegalArgumentException("<distribution> takes a <url> or coordinates (<groupId>, "
                    + "<artifactId>, <version>, <classifier>), not both; got <url>" + url + "</url> and "
                    + super.toGav());
        }
        String scheme;
        try {
            scheme = new URI(url).getScheme();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("<distribution> <url> " + url + " isn't a URL: " + e.getMessage(), e);
        }
        if (scheme == null || !URL_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("<distribution> takes an http, https or file <url>, not " + url);
        }
    }

    /**
     * Whether a groupId, artifactId, type or classifier was given, also when
     * it's the default's: {@code <distribution>9.0.0</distribution>} gives
     * only a version, which {@code <edition>} completes, while
     * {@code org.glassfish.main.distributions:glassfish:9.0.0:zip} names the
     * Full ZIP explicitly. The defaults the constructor sets don't count.
     */
    public boolean hasCoordinates() {
        return artifact || typeGiven;
    }

    /**
     * The text form, {@code <distribution>9.0.0</distribution>} or
     * {@code -Dglassfish.distribution=9.0.0}: Maven calls this method when the
     * element holds text instead of child elements. Takes a bare version,
     * {@code groupId:artifactId:version[:type[:classifier]]} as {@link #toGav()}
     * prints it, or a URL, which has a scheme and a slash, as in
     * {@code https://} or {@code file:/}.
     */
    public void set(String coordinates) {
        if (URL_TEXT.matcher(coordinates.trim()).matches()) {
            setUrl(coordinates);
            return;
        }
        String[] parts = coordinates.trim().split(":", -1);
        if (parts.length == 1) {
            setVersion(parts[0]);
            return;
        }
        if (parts.length < 3 || parts.length > 5) {
            throw new IllegalArgumentException("Expected a version, groupId:artifactId:version[:type[:classifier]] "
                    + "or a URL, got '" + coordinates + "'");
        }
        setGroupId(parts[0]);
        setArtifactId(parts[1]);
        setVersion(parts[2]);
        setType(parts.length > 3 ? parts[3] : null);
        setClassifier(parts.length > 4 ? parts[4] : null);
    }

    /**
     * Whether nothing beyond the defaults is set. Maven injects such a bean
     * for a {@code <distribution>} parameter that has a {@code -D} property but
     * was not configured, so callers treat it as "no distribution".
     */
    public boolean isEmpty() {
        return url == null
                && isBlank(getVersion())
                && isBlank(getClassifier())
                && DEFAULT_GROUP_ID.equals(getGroupId())
                && DEFAULT_ARTIFACT_ID.equals(getArtifactId())
                && DEFAULT_TYPE.equals(getType());
    }

    /** The {@link #getUrl() URL}, or else the coordinates, for messages and the staging marker. */
    @Override
    public String toGav() {
        return (url != null) ? url : super.toGav();
    }

    private static String orDefault(String value, String defaultValue) {
        return isBlank(value) ? defaultValue : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
