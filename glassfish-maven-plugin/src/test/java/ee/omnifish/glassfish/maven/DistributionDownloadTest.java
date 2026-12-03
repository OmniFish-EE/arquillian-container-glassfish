/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.maven;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.eclipse.aether.DefaultSessionData;
import org.eclipse.aether.SessionData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ee.omnifish.glassfish.maven.staging.CertImport;
import ee.omnifish.glassfish.maven.staging.DistributionCoord;
import ee.omnifish.glassfish.maven.staging.GlassFishStaging.ArtifactResolver;
import ee.omnifish.glassfish.maven.staging.StageSpec;

class DistributionDownloadTest {

    private static final String NIGHTLY = "/nightly/glassfish-8.0.6-SNAPSHOT-nightly.zip";

    /** Redirects to {@link #NIGHTLY}. */
    private static final String MOVED = "/moved/glassfish-8.0.6-SNAPSHOT-nightly.zip";

    private static final ArtifactResolver NO_ARTIFACTS = coord -> {
        throw new AssertionError("resolved " + coord.toGav());
    };

    @TempDir
    Path tmp;

    private final RecordingLog log = new RecordingLog();

    private Nightly server;

    @BeforeEach
    void start() throws IOException {
        server = new Nightly(zip("glassfish8", "nightly A"), "\"a\"");
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    @Test
    void aFirstResolutionDownloadsTheFile() throws Exception {
        Path file = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.readAllBytes(file), equalTo(server.body));
        assertThat(file.getFileName().toString(), equalTo("glassfish-8.0.6-SNAPSHOT-nightly.zip"));
        assertThat(file.startsWith(cache()), is(true));
        assertThat(server.requests, contains(NIGHTLY));
        assertThat(log.infos, hasItem(containsString("Downloading " + server.uri(NIGHTLY))));
    }

    /** A {@code 304} keeps the file, its modification time included, so the staging's fingerprint stays. */
    @Test
    void aLaterBuildAsksWhetherItChangedAndKeepsTheFileOnA304() throws Exception {
        Path first = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        FileTime modified = Files.getLastModifiedTime(first);

        Path second = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(second, equalTo(first));
        assertThat(Files.getLastModifiedTime(second), equalTo(modified));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY + " if \"a\""));
        assertThat(log.infos, hasItem(server.uri(NIGHTLY) + " is unchanged, using the cached copy"));
    }

    /** Once per build: also for another module's staging, which downloads through a download of its own. */
    @Test
    void aBuildAsksOnce() throws Exception {
        SessionData session = new DefaultSessionData();
        DistributionDownload download = download(session);

        Path first = download.resolve(url(NIGHTLY));
        Path second = download.resolve(url(NIGHTLY));
        Path third = download(session).resolve(url(NIGHTLY));

        assertThat(second, equalTo(first));
        assertThat(third, equalTo(first));
        assertThat(server.requests, contains(NIGHTLY));
    }

    /**
     * A build keeps the bytes it got first, while another one downloads a
     * newer nightly: finding the install root and unpacking it read the same.
     */
    @Test
    void aBuildKeepsTheBytesItGotFirst() throws Exception {
        SessionData first = new DefaultSessionData();
        byte[] a = server.body;
        Path firstsFile = download(first).resolve(url(NIGHTLY));
        server.change(zip("glassfish8", "nightly B"), "\"b\"");

        Path secondsFile = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        Path firstsFileAgain = download(first).resolve(url(NIGHTLY));

        assertThat(secondsFile, not(equalTo(firstsFile)));
        assertThat(Files.readAllBytes(secondsFile), equalTo(server.body));
        assertThat(firstsFileAgain, equalTo(firstsFile));
        assertThat(Files.readAllBytes(firstsFileAgain), equalTo(a));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY + " if \"a\""));
    }

    @Test
    void aNewerDownloadKeepsTheOneItReplacedAndRemovesOlderOnes() throws Exception {
        Path a = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        server.change(zip("glassfish8", "nightly B"), "\"b\"");
        Path b = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        server.change(zip("glassfish8", "nightly C"), "\"c\"");

        Path c = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.exists(a), is(false));
        assertThat(Files.exists(b), is(true));
        assertThat(Files.exists(c), is(true));
        assertThat(entries(c.getParent().getParent()), containsInAnyOrder(".lock", "download.properties",
                b.getParent().getFileName().toString(), c.getParent().getFileName().toString()));
    }

    /** A server whose validators change while its bytes don't, or that sends none, doesn't re-stage. */
    @Test
    void theSameBytesUnderANewETagKeepTheFile() throws Exception {
        Path first = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        FileTime modified = Files.getLastModifiedTime(first);
        server.change(server.body, "\"a2\"");

        Path second = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(second, equalTo(first));
        assertThat(Files.getLastModifiedTime(second), equalTo(modified));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY + " if \"a\"", NIGHTLY + " if \"a2\""));
    }

    @Test
    void aRedirectIsFollowed() throws Exception {
        Path file = download(new DefaultSessionData()).resolve(url(MOVED));

        assertThat(Files.readAllBytes(file), equalTo(server.body));
        assertThat(server.requests, contains(MOVED, NIGHTLY));
    }

    @Test
    void aMissingFileFailsAndNamesTheUrl() {
        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url("/nightly/missing.zip")));

        assertThat(e.getMessage(), equalTo("Downloading " + server.uri("/nightly/missing.zip")
                + " failed: HTTP 404"));
    }

    /** An error page, sent as a {@code 200}, is no ZIP, and the cached download stays current. */
    @Test
    void anErrorPageFailsAndLeavesTheCachedFile() throws Exception {
        Path cached = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        server.change("<html>Not today</html>".getBytes(UTF_8), "\"page\"");

        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url(NIGHTLY)));
        Path offline = offline(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(e.getMessage(), containsString("Downloading " + server.uri(NIGHTLY)
                + " failed: it isn't a ZIP or a JAR"));
        assertThat(offline, equalTo(cached));
        assertThat(entries(cached.getParent().getParent()), containsInAnyOrder(".lock", "download.properties",
                cached.getParent().getFileName().toString()));
    }

    @Test
    void offlineUsesTheCachedFileWithoutAsking() throws Exception {
        Path cached = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        Path offline = offline(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(offline, equalTo(cached));
        assertThat(server.requests, contains(NIGHTLY));
        assertThat(log.infos, hasItem("Offline, using the cached copy of " + server.uri(NIGHTLY)));
    }

    @Test
    void offlineWithoutACachedFileFails() {
        IOException e = assertThrows(IOException.class,
                () -> offline(new DefaultSessionData()).resolve(url(NIGHTLY)));

        assertThat(e.getMessage(), containsString("Offline, and " + server.uri(NIGHTLY) + " wasn't downloaded"));
        assertThat(server.requests, empty());
    }

    @Test
    void aFileUrlIsUsedWhereItIs() throws Exception {
        Path zip = Files.write(tmp.resolve("glassfish.zip"), server.body);

        Path file = download(new DefaultSessionData()).resolve(url(zip.toUri().toString()));

        assertThat(file, equalTo(zip));
        assertThat(Files.exists(cache()), is(false));
    }

    /**
     * A changed nightly is staged afresh, also with the same size, and the
     * same bytes under a new {@code ETag} aren't.
     */
    @Test
    void aChangedNightlyIsStagedAfresh() throws Exception {
        byte[] b = zip("glassfish8", "nightly B");
        assertThat(b.length, equalTo(server.body.length));
        Path stage = tmp.resolve("stage");
        Path marker = stage.resolve("glassfish8/marker.txt");

        stage(stage);
        String staged = Files.readString(marker);
        server.change(b, "\"b\"");
        stage(stage);
        String restaged = Files.readString(marker);
        Path dropped = Files.writeString(stage.resolve("glassfish8/dropped.txt"), "dropped");
        server.change(b, "\"b2\"");
        stage(stage);

        assertThat(staged, equalTo("nightly A"));
        assertThat(restaged, equalTo("nightly B"));
        assertThat(Files.exists(dropped), is(true));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY + " if \"a\"", NIGHTLY + " if \"b\""));
    }

    /** Stage the nightly in a build of its own. */
    private void stage(Path stage) throws Exception {
        Stager stager = new Stager(NO_ARTIFACTS, download(new DefaultSessionData()), log);
        StageSpec spec = stager.spec(url(NIGHTLY), stage.toFile(), false, null, null, null, false, CertImport.NONE,
                "<home>");
        stager.stage(spec);
    }

    private DistributionDownload download(SessionData session) {
        return new DistributionDownload(cache(), false, session, uri -> DistributionDownload.client(null), log);
    }

    private DistributionDownload offline(SessionData session) {
        return new DistributionDownload(cache(), true, session, uri -> {
            throw new AssertionError("asked " + uri + " offline");
        }, log);
    }

    private Path cache() {
        return tmp.resolve("cache");
    }

    private DistributionCoord url(String pathOrUrl) {
        DistributionCoord distribution = new DistributionCoord();
        distribution.setUrl(pathOrUrl.startsWith("/") ? server.uri(pathOrUrl).toString() : pathOrUrl);
        return distribution;
    }

    private static List<String> entries(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.map(entry -> entry.getFileName().toString()).collect(Collectors.toList());
        }
    }

    /** A distribution ZIP whose install {@code root} holds {@code marker.txt}, the same bytes on every call. */
    private static byte[] zip(String root, String marker) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            ZipEntry entry = new ZipEntry(root + "/marker.txt");
            entry.setTime(0);
            out.putNextEntry(entry);
            out.write(marker.getBytes(UTF_8));
            out.closeEntry();
        }
        return bytes.toByteArray();
    }

    /**
     * Serves a nightly at {@link #NIGHTLY}, which a test changes, with an
     * {@code ETag}, and answers a request that has the current one with a
     * {@code 304}. {@link #MOVED} redirects to it; anything else is missing.
     */
    private static final class Nightly {

        final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        private final HttpServer server;

        volatile byte[] body;

        private volatile String etag;

        Nightly(byte[] body, String etag) throws IOException {
            this.body = body;
            this.etag = etag;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        void change(byte[] body, String etag) {
            this.body = body;
            this.etag = etag;
        }

        URI uri(String path) {
            return URI.create("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort()
                    + path);
        }

        void stop() {
            server.stop(0);
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            requests.add(path + ((ifNoneMatch == null) ? "" : " if " + ifNoneMatch));
            try {
                if (path.equals(MOVED)) {
                    exchange.getResponseHeaders().set("Location", NIGHTLY);
                    exchange.sendResponseHeaders(302, -1);
                } else if (!path.equals(NIGHTLY)) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (etag.equals(ifNoneMatch)) {
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    byte[] sent = body;
                    exchange.getResponseHeaders().set("ETag", etag);
                    exchange.sendResponseHeaders(200, sent.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(sent);
                    }
                }
            } finally {
                exchange.close();
            }
        }
    }
}
