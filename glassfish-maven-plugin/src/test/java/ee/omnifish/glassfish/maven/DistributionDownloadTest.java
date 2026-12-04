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
import static org.hamcrest.Matchers.hasSize;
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
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    /** Another build, which a test serves. */
    private static final String OTHER = "/nightly/glassfish-8.0.6-SNAPSHOT-other.zip";

    private static final ArtifactResolver NO_ARTIFACTS = coord -> {
        throw new AssertionError("resolved " + coord.toGav());
    };

    @TempDir
    Path tmp;

    private final RecordingLog log = new RecordingLog();

    /** What names the build of each session, which stands for a process of its own. */
    private final Map<SessionData, String> owners = new IdentityHashMap<>();

    /** The builds that ended, whose leases no longer count. */
    private final Set<String> ended = new HashSet<>();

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

    /** Versions that no running build uses go, once the builds that used them ended. */
    @Test
    void aVersionNoRunningBuildUsesIsRemoved() throws Exception {
        SessionData first = new DefaultSessionData();
        SessionData second = new DefaultSessionData();
        Path a = download(first).resolve(url(NIGHTLY));
        server.change(zip("glassfish8", "nightly B"), "\"b\"");
        Path b = download(second).resolve(url(NIGHTLY));
        end(first);
        end(second);
        server.change(zip("glassfish8", "nightly C"), "\"c\"");

        Path c = download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.exists(a), is(false));
        assertThat(Files.exists(b), is(false));
        assertThat(entries(c.getParent().getParent()), containsInAnyOrder(".lock", "download.properties",
                c.getParent().getFileName().toString()));
    }

    /**
     * A running build keeps the version it pinned, however many newer ones
     * other builds download meanwhile, and its next module still reads it.
     */
    @Test
    void aRunningBuildsVersionSurvivesNewerDownloads() throws Exception {
        SessionData running = new DefaultSessionData();
        byte[] a = server.body;
        Path pinned = download(running).resolve(url(NIGHTLY));
        for (String build : List.of("B", "C", "D")) {
            server.change(zip("glassfish8", "nightly " + build), "\"" + build + "\"");
            SessionData other = new DefaultSessionData();
            download(other).resolve(url(NIGHTLY));
            end(other);
        }

        Path nextModules = download(running).resolve(url(NIGHTLY));

        assertThat(nextModules, equalTo(pinned));
        assertThat(Files.readAllBytes(nextModules), equalTo(a));
        assertThat(entries(pinned.getParent().getParent()), hasSize(4));

        end(running);
        server.change(zip("glassfish8", "nightly E"), "\"E\"");
        download(new DefaultSessionData()).resolve(url(NIGHTLY));

        assertThat(Files.exists(pinned), is(false));
    }

    /** The leases of builds that ended go, also from a version that stays, as an unchanged nightly does. */
    @Test
    void theLeasesOfBuildsThatEndedGo() throws Exception {
        for (int build = 0; build < 5; build++) {
            SessionData ended = new DefaultSessionData();
            download(ended).resolve(url(NIGHTLY));
            end(ended);
        }
        SessionData running = new DefaultSessionData();

        Path file = download(running).resolve(url(NIGHTLY));

        assertThat(entries(file.getParent()), containsInAnyOrder(file.getFileName().toString(),
                DistributionDownload.Leases.PREFIX + owner(running)));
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

    /** The validators go to the resource that sent them, not to the URL that redirects to it. */
    @Test
    void aLaterBuildAsksTheResourceARedirectLeadsTo() throws Exception {
        Path first = download(new DefaultSessionData()).resolve(url(MOVED));

        Path second = download(new DefaultSessionData()).resolve(url(MOVED));

        assertThat(second, equalTo(first));
        assertThat(server.requests, contains(MOVED, NIGHTLY, MOVED, NIGHTLY + " if \"a\""));
    }

    /**
     * Two resources may share an ETag, as one made of a file's size and time
     * does, so a URL that now redirects to another resource gets that one in
     * full: its validators would make it answer a 304 for the other bytes.
     */
    @Test
    void aRedirectToAnotherResourceGetsItInFullAlsoWithTheSameETag() throws Exception {
        byte[] other = zip("glassfish8", "nightly O");
        server.serve(OTHER, other, "\"a\"");
        server.redirect(LATEST, NIGHTLY);
        Path first = download(new DefaultSessionData()).resolve(url(LATEST));
        server.redirect(LATEST, OTHER);

        Path second = download(new DefaultSessionData()).resolve(url(LATEST));

        assertThat(Files.readAllBytes(first), equalTo(server.body));
        assertThat(Files.readAllBytes(second), equalTo(other));
        assertThat(server.requests, contains(LATEST, NIGHTLY, LATEST, OTHER));
    }

    /** Each hop goes through the client, and so the proxy, for its own URL, as nonProxyHosts may tell them apart. */
    @Test
    void eachHopOfARedirectGetsTheClientForItsUrl() throws Exception {
        List<URI> asked = Collections.synchronizedList(new ArrayList<>());
        DistributionDownload download = new DistributionDownload(cache(), false, new DefaultSessionData(), uri -> {
            asked.add(uri);
            return DistributionDownload.client(null);
        }, leases(new DefaultSessionData()), log);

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
        server.serve("/files/download?mirror=1", mirrored, "\"m\"");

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

    /** A download for the build of {@code session}, which stands for a process of its own. */
    private DistributionDownload download(SessionData session) {
        return new DistributionDownload(cache(), false, session, uri -> DistributionDownload.client(null),
                leases(session), log);
    }

    private DistributionDownload offline(SessionData session) {
        return new DistributionDownload(cache(), true, session, uri -> {
            throw new AssertionError("asked " + uri + " offline");
        }, leases(session), log);
    }

    /**
     * The leases of the build of {@code session}: files named after it, held
     * until it ends, as a process's locks are. {@link DownloadLeasesTest}
     * tests the locks themselves, which processes of their own need.
     */
    private DistributionDownload.Leases leases(SessionData session) {
        String build = owner(session);
        return new DistributionDownload.Leases() {

            @Override
            public void take(Path version) throws IOException {
                Path lease = version.resolve(PREFIX + build);
                if (!Files.exists(lease)) {
                    Files.createFile(lease);
                }
            }

            @Override
            public boolean isHeld(Path lease) {
                return !ended.contains(lease.getFileName().toString().substring(PREFIX.length()));
            }
        };
    }

    private String owner(SessionData session) {
        return owners.computeIfAbsent(session, build -> "build" + (owners.size() + 1));
    }

    /** End the build of {@code session}, as its process would. */
    private void end(SessionData session) {
        ended.add(owner(session));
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
     * {@code 304}, as it does for the other resources a test serves.
     * {@link #MOVED} redirects to it, and a test may redirect other paths;
     * anything else is missing.
     */
    private static final class Nightly {

        final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        private final HttpServer server;

        private final Map<String, String> redirects = new ConcurrentHashMap<>(Map.of(MOVED, NIGHTLY));

        private final Map<String, Resource> others = new ConcurrentHashMap<>();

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

        void serve(String path, byte[] body, String etag) {
            others.put(path, new Resource(body, etag));
        }

        void redirect(String path, String location) {
            redirects.put(path, location);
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
            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            requests.add(path + ((ifNoneMatch == null) ? "" : " if " + ifNoneMatch));
            Resource other = others.get(path);
            byte[] sent = (other != null) ? other.body : body;
            String sentEtag = (other != null) ? other.etag : etag;
            try {
                if (redirects.containsKey(path)) {
                    exchange.getResponseHeaders().set("Location", redirects.get(path));
                    exchange.sendResponseHeaders(302, -1);
                } else if (!path.equals(NIGHTLY) && other == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (sentEtag.equals(ifNoneMatch)) {
                    exchange.sendResponseHeaders(304, -1);
                } else {
                    exchange.getResponseHeaders().set("ETag", sentEtag);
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

    /** What the server serves at a path of a test's. */
    private static final class Resource {

        final byte[] body;
        final String etag;

        Resource(byte[] body, String etag) {
            this.body = body;
            this.etag = etag;
        }
    }
}
