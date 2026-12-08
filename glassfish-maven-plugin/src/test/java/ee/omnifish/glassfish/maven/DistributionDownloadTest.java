/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.maven;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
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

    /** Redirects to what a test says. */
    private static final String LATEST = "/latest/glassfish.zip";

    private static final ArtifactResolver NO_ARTIFACTS = coord -> {
        throw new AssertionError("resolved " + coord.toGav());
    };

    @TempDir
    Path tmp;

    private final RecordingLog log = new RecordingLog();

    private Nightly server;

    @BeforeEach
    void start() throws IOException {
        server = new Nightly(zip("glassfish8", "nightly A"));
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    @Test
    void aFirstResolutionDownloadsTheFile() throws Exception {
        Path file = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.readAllBytes(file), equalTo(server.body));
        assertThat(file, equalTo(downloads().resolve(sha256(server.uri(NIGHTLY).toString()))
                .resolve("glassfish-8.0.6-SNAPSHOT-nightly.zip")));
        assertThat(server.requests, contains(NIGHTLY));
        assertThat(log.infos, hasItem(containsString("Downloading " + server.uri(NIGHTLY))));
    }

    /** Its SHA-256 goes next to it, as sha256sum writes it, and in the log, for a CI script to say what it tested. */
    @Test
    void aDownloadsSha256GoesNextToItAndInTheLog() throws Exception {
        Path file = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.readString(file.resolveSibling("glassfish-8.0.6-SNAPSHOT-nightly.zip.sha256")),
                equalTo(sha256(server.body) + "  glassfish-8.0.6-SNAPSHOT-nightly.zip\n"));
        assertThat(log.infos, hasItem(containsString(", SHA-256 " + sha256(server.body))));
    }

    /** Once per build: also for another module's staging, which downloads through a download of its own. */
    @Test
    void aBuildDownloadsOnce() throws Exception {
        SessionData session = new DefaultSessionData();
        DistributionDownload download = download(session);

        Path first = download.resolve(url(NIGHTLY));
        Path second = download.resolve(url(NIGHTLY));
        Path third = download(session).resolve(url(NIGHTLY));

        assertThat(second, equalTo(first));
        assertThat(third, equalTo(first));
        assertThat(server.requests, contains(NIGHTLY));
    }

    /** Two modules of a parallel build: the second waits for the first's download, and uses it. */
    @Test
    void theModulesOfAParallelBuildDownloadOnce() throws Exception {
        SessionData session = new DefaultSessionData();
        server.holdNext();
        Module first = new Module(() -> download(session).resolve(url(NIGHTLY)));
        assertThat(server.held.await(30, SECONDS), is(true));
        Module second = new Module(() -> download(session).resolve(url(NIGHTLY)));
        second.awaitWaiting();

        server.release();

        assertThat(second.file(), equalTo(first.file()));
        assertThat(server.requests, contains(NIGHTLY));
    }

    /** Nothing is kept for later builds: every build downloads, with a plain GET, and gets a new nightly. */
    @Test
    void everyBuildDownloadsAgain() throws Exception {
        Path first = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        server.body = zip("glassfish8", "nightly B");

        Path second = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(second, equalTo(first));
        assertThat(Files.readAllBytes(second), equalTo(server.body));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY));
        assertThat(entries(second.getParent()), containsInAnyOrder(second.getFileName().toString(),
                second.getFileName() + ".sha256"));
        assertThat(Files.readString(DistributionDownload.checksumOf(second)), startsWith(sha256(server.body) + " "));
    }

    /** Two URLs with the same file name each get a directory of their own. */
    @Test
    void urlsWithTheSameFileNameDontMeet() throws Exception {
        byte[] other = zip("glassfish8", "nightly O");
        server.serve("/other/glassfish-8.0.6-SNAPSHOT-nightly.zip", other);
        SessionData session = new DefaultSessionData();

        Path nightly = download(session).resolve(url(NIGHTLY));
        Path others = download(session).resolve(url("/other/glassfish-8.0.6-SNAPSHOT-nightly.zip"));

        assertThat(others, not(equalTo(nightly)));
        assertThat(Files.readAllBytes(nightly), equalTo(server.body));
        assertThat(Files.readAllBytes(others), equalTo(other));
    }

    @Test
    void aRedirectIsFollowed() throws Exception {
        Path file = download(new DefaultSessionData()).resolve(url(MOVED));

        assertThat(Files.readAllBytes(file), equalTo(server.body));
        assertThat(server.requests, contains(MOVED, NIGHTLY));
    }

    /** Each hop goes through the client, and so the proxy, for its own URL, as nonProxyHosts may tell them apart. */
    @Test
    void eachHopOfARedirectGetsTheClientForItsUrl() throws Exception {
        List<URI> asked = Collections.synchronizedList(new ArrayList<>());
        DistributionDownload download = new DistributionDownload(downloads(), false, new DefaultSessionData(),
                uri -> {
                    asked.add(uri);
                    return DistributionDownload.client(null);
                }, log);

        download.resolve(url(MOVED));

        assertThat(asked, contains(server.uri(MOVED), server.uri(NIGHTLY)));
    }

    @Test
    void aRedirectLoopFails() {
        server.redirect(LATEST, LATEST);

        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url(LATEST)));

        assertThat(e.getMessage(), equalTo("Downloading " + server.uri(LATEST) + " failed: more than 10 redirects"));
    }

    @Test
    void aRedirectToAnotherSchemeFails() {
        server.redirect(LATEST, "ftp://example.org/glassfish.zip");

        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url(LATEST)));

        assertThat(e.getMessage(), equalTo("Downloading " + server.uri(LATEST) + " failed: " + server.uri(LATEST)
                + " redirects to ftp://example.org/glassfish.zip, which isn't http or https"));
    }

    /** A redirect to a query alone keeps the path, as RFC 3986 has it, and java.net.URI's resolve doesn't. */
    @Test
    void aRedirectToAQueryKeepsThePath() throws Exception {
        byte[] mirrored = zip("glassfish8", "nightly M");
        server.redirect("/files/download", "?mirror=1");
        server.serve("/files/download?mirror=1", mirrored);

        Path file = download(new DefaultSessionData()).resolve(url("/files/download"));

        assertThat(Files.readAllBytes(file), equalTo(mirrored));
        assertThat(server.requests, contains("/files/download", "/files/download?mirror=1"));
    }

    @Test
    void aMissingFileFailsAndNamesTheUrl() {
        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url("/nightly/missing.zip")));

        assertThat(e.getMessage(), equalTo("Downloading " + server.uri("/nightly/missing.zip")
                + " failed: HTTP 404"));
    }

    /** An error page, sent as a {@code 200}, is no ZIP, and the earlier build's download stays as it was. */
    @Test
    void anErrorPageFailsAndLeavesTheEarlierDownload() throws Exception {
        byte[] a = server.body;
        Path earlier = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        server.body = "<html>Not today</html>".getBytes(UTF_8);

        IOException e = assertThrows(IOException.class,
                () -> download(new DefaultSessionData()).resolve(url(NIGHTLY)));

        assertThat(e.getMessage(), containsString("Downloading " + server.uri(NIGHTLY)
                + " failed: it isn't a ZIP or a JAR"));
        assertThat(Files.readAllBytes(earlier), equalTo(a));
        assertThat(entries(earlier.getParent()), containsInAnyOrder(earlier.getFileName().toString(),
                earlier.getFileName() + ".sha256"));
        assertThat(Files.readString(DistributionDownload.checksumOf(earlier)), startsWith(sha256(a) + " "));
    }

    @Test
    void offlineUsesAnEarlierDownloadWithoutAsking() throws Exception {
        Path earlier = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        Path offline = offline(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(offline, equalTo(earlier));
        assertThat(server.requests, contains(NIGHTLY));
        assertThat(log.infos, hasItem("Offline, using " + earlier + ", which an earlier build downloaded from "
                + server.uri(NIGHTLY) + ", SHA-256 " + sha256(server.body)));
    }

    /** A download that a build without the SHA-256 file left gets one offline too. */
    @Test
    void offlineWritesAMissingSha256() throws Exception {
        Path earlier = download(new DefaultSessionData()).resolve(url(NIGHTLY));
        Files.delete(DistributionDownload.checksumOf(earlier));

        offline(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.readString(DistributionDownload.checksumOf(earlier)),
                equalTo(sha256(server.body) + "  glassfish-8.0.6-SNAPSHOT-nightly.zip\n"));
    }

    @Test
    void offlineWithoutAnEarlierDownloadFails() {
        IOException e = assertThrows(IOException.class,
                () -> offline(new DefaultSessionData()).resolve(url(NIGHTLY)));

        assertThat(e.getMessage(), containsString("Offline, and no earlier build left a download of "
                + server.uri(NIGHTLY)));
        assertThat(server.requests, empty());
    }

    @Test
    void aFileUrlIsUsedWhereItIs() throws Exception {
        Path zip = Files.write(tmp.resolve("glassfish.zip"), server.body);

        Path file = download(new DefaultSessionData()).resolve(url(zip.toUri().toString()));

        assertThat(file, equalTo(zip));
        assertThat(Files.exists(downloads()), is(false));
        assertThat(entries(tmp), not(hasItem("glassfish.zip.sha256")));
    }

    /**
     * A changed nightly is staged afresh, also with the same size, and the
     * same bytes downloaded again aren't.
     */
    @Test
    void aChangedNightlyIsStagedAfresh() throws Exception {
        byte[] b = zip("glassfish8", "nightly B");
        assertThat(b.length, equalTo(server.body.length));
        Path stage = tmp.resolve("stage");
        Path marker = stage.resolve("glassfish8/marker.txt");

        stage(stage);
        String staged = Files.readString(marker);
        server.body = b;
        stage(stage);
        String restaged = Files.readString(marker);
        Path dropped = Files.writeString(stage.resolve("glassfish8/dropped.txt"), "dropped");
        stage(stage);

        assertThat(staged, equalTo("nightly A"));
        assertThat(restaged, equalTo("nightly B"));
        assertThat(Files.exists(dropped), is(true));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY, NIGHTLY));
    }

    /**
     * A build in a sibling module, which runs in a directory of its own, and
     * so downloads into its own target, but shares the pool's stage
     * directory: the same bytes, in another file, with a newer modification
     * time, leave the install alone, and a new nightly stages it afresh.
     */
    @Test
    void aSiblingModulesDownloadOfTheSameBytesLeavesTheSharedStageAlone() throws Exception {
        Path stage = tmp.resolve("stage");
        Path moduleA = tmp.resolve("module-a/target/glassfish-downloads");
        Path moduleB = tmp.resolve("module-b/target/glassfish-downloads");
        stage(stage, moduleA);
        try (Stream<Path> files = Files.walk(moduleA)) {
            for (Path file : files.collect(Collectors.toList())) {
                Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
            }
        }
        Path dropped = Files.writeString(stage.resolve("glassfish8/dropped.txt"), "dropped");

        stage(stage, moduleB);
        boolean kept = Files.exists(dropped);
        server.body = zip("glassfish8", "nightly B");
        stage(stage, moduleB);

        assertThat(kept, is(true));
        assertThat(Files.readString(stage.resolve("glassfish8/marker.txt")), equalTo("nightly B"));
        assertThat(server.requests, contains(NIGHTLY, NIGHTLY, NIGHTLY));
    }

    /** Stage the nightly in a build of its own. */
    private void stage(Path stage) throws Exception {
        stage(stage, downloads());
    }

    /** Stage the nightly in a build of its own, which downloads into {@code downloads}. */
    private void stage(Path stage, Path downloads) throws Exception {
        DistributionDownload download = new DistributionDownload(downloads, false, new DefaultSessionData(),
                uri -> DistributionDownload.client(null), log);
        Stager stager = new Stager(NO_ARTIFACTS, download, log);
        StageSpec spec = stager.spec(url(NIGHTLY), stage.toFile(), false, null, null, null, false, CertImport.NONE,
                "<home>");
        stager.stage(spec);
    }

    /** A download for the build of {@code session}. */
    private DistributionDownload download(SessionData session) {
        return new DistributionDownload(downloads(), false, session, uri -> DistributionDownload.client(null), log);
    }

    private DistributionDownload offline(SessionData session) {
        return new DistributionDownload(downloads(), true, session, uri -> {
            throw new AssertionError("asked " + uri + " offline");
        }, log);
    }

    private Path downloads() {
        return tmp.resolve("downloads");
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

    private static String sha256(String text) throws Exception {
        return sha256(text.getBytes(UTF_8));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes)));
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

    /** What a module of a parallel build resolves, on a thread of its own. */
    private static final class Module {

        private final Thread thread;
        private volatile Path file;
        private volatile Exception failure;

        Module(Resolution resolution) {
            thread = new Thread(() -> {
                try {
                    file = resolution.run();
                } catch (Exception e) {
                    failure = e;
                }
            });
            thread.start();
        }

        /** Wait until it waits: for the other module's download, or with its own request, for the server. */
        void awaitWaiting() throws InterruptedException {
            long deadline = System.nanoTime() + SECONDS.toNanos(30);
            while (thread.getState() == Thread.State.RUNNABLE || thread.getState() == Thread.State.NEW) {
                assertThat("still running", System.nanoTime() < deadline, is(true));
                Thread.sleep(10);
            }
        }

        Path file() throws Exception {
            thread.join(SECONDS.toMillis(30));
            if (failure != null) {
                throw failure;
            }
            assertThat("ended", thread.isAlive(), is(false));
            return file;
        }
    }

    @FunctionalInterface
    private interface Resolution {
        Path run() throws Exception;
    }

    /**
     * Serves a nightly at {@link #NIGHTLY}, which a test changes, and what
     * else a test serves. {@link #MOVED} redirects to it, and a test may
     * redirect other paths; anything else is missing. A request that asks
     * whether the file changed is recorded as such.
     */
    private static final class Nightly {

        final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        /** Counted down once the request that {@link #holdNext()} holds arrived. */
        final CountDownLatch held = new CountDownLatch(1);

        private final CountDownLatch released = new CountDownLatch(1);

        private final HttpServer server;

        private final Map<String, String> redirects = new ConcurrentHashMap<>(Map.of(MOVED, NIGHTLY));

        private final Map<String, byte[]> others = new ConcurrentHashMap<>();

        volatile byte[] body;

        private volatile boolean holding;

        Nightly(byte[] body) throws IOException {
            this.body = body;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        void serve(String path, byte[] body) {
            others.put(path, body);
        }

        void redirect(String path, String location) {
            redirects.put(path, location);
        }

        /** Hold the next request until {@link #release()}. */
        void holdNext() {
            holding = true;
        }

        void release() {
            released.countDown();
        }

        URI uri(String path) {
            return URI.create("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort()
                    + path);
        }

        void stop() {
            server.stop(0);
        }

        private void handle(HttpExchange exchange) throws IOException {
            URI requested = exchange.getRequestURI();
            String query = requested.getRawQuery();
            String path = requested.getPath() + ((query == null) ? "" : "?" + query);
            boolean conditional = exchange.getRequestHeaders().containsKey("If-None-Match")
                    || exchange.getRequestHeaders().containsKey("If-Modified-Since");
            requests.add(path + (conditional ? " if changed" : ""));
            byte[] sent = path.equals(NIGHTLY) ? body : others.get(path);
            try {
                if (holding) {
                    holding = false;
                    held.countDown();
                    released.await(30, SECONDS);
                }
                if (redirects.containsKey(path)) {
                    exchange.getResponseHeaders().set("Location", redirects.get(path));
                    exchange.sendResponseHeaders(302, -1);
                } else if (sent == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, sent.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(sent);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        }
    }
}
