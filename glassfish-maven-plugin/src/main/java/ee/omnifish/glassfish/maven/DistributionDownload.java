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
package ee.omnifish.glassfish.maven;

import static java.net.HttpURLConnection.HTTP_NOT_MODIFIED;
import static java.net.HttpURLConnection.HTTP_OK;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import org.apache.maven.plugin.logging.Log;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.SessionData;
import org.eclipse.aether.repository.Proxy;
import org.eclipse.aether.repository.RemoteRepository;

import ee.omnifish.glassfish.maven.staging.DistributionCoord;

/**
 * Fetches a {@code <distribution>} that a URL gives, for {@link Stager}: a
 * {@code file:} URL is used where it is, and an {@code http} or
 * {@code https} one is downloaded into a cache in the local repository,
 * {@code .cache/glassfish-maven-plugin}, which survives {@code mvn clean},
 * and which builds share.
 *
 * <p>Each URL has a directory of its own there, named by the SHA-256 of the
 * URL. A download is kept in it under the SHA-256 of its content, and never
 * changes once written. {@code download.properties} names the current one,
 * with the validators the server sent for it, and the resource that sent
 * them. Every resolution of a URL in one Maven invocation returns the same
 * file, since the first one is pinned in the session's data. So finding the
 * install root and unpacking it read the same bytes, also while another
 * Maven downloads a newer nightly. The build leases the version it pinned,
 * with a file named after its process: its id, and when it started, as an
 * id may be used again, as in a container that runs every build as the same
 * one. The cache keeps a version for as long as a process that leased it
 * runs, however many newer ones arrive meanwhile. It removes the others.
 *
 * <p>A build asks the server once per URL, with a conditional GET. A
 * {@code 304}, or a {@code 200} with the same bytes, keeps the current file,
 * modification time included, so the staging's fingerprint doesn't change,
 * and the install isn't staged again. Redirects are followed one hop at a
 * time, each through the proxy for its own host, and the validators go only
 * to the resource that sent them: two resources may share an {@code ETag},
 * so a URL that now redirects elsewhere is downloaded in full. Offline, the
 * current file is used without asking.
 *
 * <p>Concurrency: a URL's directory changes only under its lock file, which
 * a Maven in another process takes too, and on a monitor that the copies of
 * this class in every class loader share, as both plugins' realms have one.
 */
final class DistributionDownload {

    private static final String CACHE = ".cache/glassfish-maven-plugin";

    /** The record of a URL's current download. */
    private static final String CURRENT = "download.properties";

    private static final String LOCK_FILE = ".lock";

    /** A version's lease of a build, followed by the build's {@link #processId}. */
    private static final String LEASE_PREFIX = ".lease-";

    private static final String KEY_URL = "url";

    /** The resource the validators came from, after any redirects. */
    private static final String KEY_RESOURCE = "resource";
    private static final String KEY_SHA256 = "sha256";
    private static final String KEY_FILE = "file";
    private static final String KEY_ETAG = "etag";
    private static final String KEY_LAST_MODIFIED = "lastModified";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    /** How long a server may take to answer, before its body. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(2);

    private static final String USER_AGENT = "glassfish-maven-plugin";

    private static final int MAX_REDIRECTS = 10;

    private static final List<Integer> REDIRECTS = List.of(301, 302, 303, 307, 308);

    private final Path cacheRoot;
    private final boolean offline;
    private final SessionData pins;
    private final Function<URI, HttpClient> clients;
    private final String owner;
    private final Predicate<String> running;
    private final Log log;

    /**
     * Downloads into the session's local repository, through the proxy its
     * settings give, unless it's offline, for this process's build.
     */
    DistributionDownload(RepositorySystemSession session, Log log) {
        this(session.getLocalRepository().getBasedir().toPath().resolve(CACHE), session.isOffline(), session.getData(),
                uri -> client(proxy(session, uri, log)), processId(ProcessHandle.current()),
                DistributionDownload::isRunning, log);
    }

    /**
     * Package-private for unit tests, which download from a server of their
     * own, and whose builds stand for processes.
     *
     * @param clients the client for a URI, through the proxy for its host
     * @param owner what names the build, which leases what it pins
     * @param running whether the build {@code owner} names runs
     */
    DistributionDownload(Path cacheRoot, boolean offline, SessionData pins, Function<URI, HttpClient> clients,
                         String owner, Predicate<String> running, Log log) {
        this.cacheRoot = cacheRoot;
        this.offline = offline;
        this.pins = pins;
        this.clients = clients;
        this.owner = owner;
        this.running = running;
        this.log = log;
    }

    /**
     * The file {@code distribution}'s URL gives: a {@code file:} URL's own,
     * else its download, the one this session got first, which this build
     * leases.
     */
    Path resolve(DistributionCoord distribution) throws IOException {
        URI uri = URI.create(distribution.getUrl());
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return localFile(uri);
        }

        String pin = DistributionDownload.class.getName() + ":" + uri;
        Object pinned = pins.get(pin);
        if (pinned != null) {
            return (Path) pinned;
        }

        return withLock(cacheRoot.resolve(sha256(uri.toString().getBytes(UTF_8))), dir -> {
            // Another module of this build may have fetched it meanwhile.
            Object fetched = pins.get(pin);
            if (fetched != null) {
                return (Path) fetched;
            }

            Path file = fetch(uri, dir, distribution.fileName());
            Path lease = file.resolveSibling(LEASE_PREFIX + owner);
            if (!Files.exists(lease)) {
                Files.createFile(lease);
            }
            pins.set(pin, file);
            prune(dir, file);
            return file;
        });
    }

    /** The current download of {@code uri}, after asking its server, unless offline. Runs under the lock. */
    private Path fetch(URI uri, Path dir, String fileName) throws IOException {
        Properties current = readCurrent(dir);
        Path currentFile = currentFile(dir, current);
        if (offline) {
            if (currentFile == null) {
                throw new IOException("Offline, and " + uri + " wasn't downloaded before; build once online");
            }
            log.info("Offline, using the cached copy of " + uri);
            return currentFile;
        }

        HttpResponse<InputStream> response = get(uri, (currentFile == null) ? null : current);
        try (InputStream body = response.body()) {
            if (response.statusCode() == HTTP_NOT_MODIFIED && currentFile != null) {
                log.info(uri + " is unchanged, using the cached copy");
                return currentFile;
            }
            if (response.statusCode() != HTTP_OK) {
                throw new IOException("Downloading " + uri + " failed: HTTP " + response.statusCode());
            }

            return download(uri, response, body, dir, fileName, currentFile);
        }
    }

    /**
     * Download {@code body} next to the current file, and keep it, unless
     * it has the current file's bytes, which then stays as it is. Anything
     * but a ZIP, as which a JAR counts too, fails, as for an error page or a
     * cut-off download, and leaves the current file as it was.
     */
    private Path download(URI uri, HttpResponse<InputStream> response, InputStream body, Path dir, String fileName,
                          Path currentFile) throws IOException {
        OptionalLong length = response.headers().firstValueAsLong("Content-Length");
        log.info("Downloading " + uri + (length.isPresent() ? " (" + megabytes(length.getAsLong()) + ")" : ""));
        long start = System.nanoTime();
        MessageDigest digest = sha256();
        // Under the lock, so no other download writes it; not a temporary file, whose permissions the umask doesn't set.
        Path part = dir.resolve(fileName + ".part");
        try {
            long size = Files.copy(new DigestInputStream(body, digest), part, REPLACE_EXISTING);
            if (length.isPresent() && size != length.getAsLong()) {
                throw new IOException("Downloading " + uri + " failed: it ended after " + size + " of "
                        + length.getAsLong() + " bytes");
            }
            requireZip(uri, part);

            String sha256 = hex(digest.digest());
            Path file = dir.resolve(sha256).resolve(fileName);
            if (!Files.isRegularFile(file)) {
                Files.createDirectories(file.getParent());
                Files.move(part, file, ATOMIC_MOVE);
            }
            writeCurrent(dir, uri, response.uri(), sha256, fileName, response.headers());
            if (file.equals(currentFile)) {
                log.info(uri + " is unchanged, using the cached copy");
                return file;
            }

            log.info("Downloaded " + uri + " in " + Duration.ofNanos(System.nanoTime() - start).toSeconds() + " s");
            return file;
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /**
     * GET {@code uri}, following its redirects one hop at a time: each through
     * the client for its own host, and so its proxy, and with the validators
     * of {@code current} only to the resource that sent them. A redirect from
     * {@code https} to {@code http} is refused, as the JDK's own following
     * does.
     *
     * @param current the record of the current download, or {@code null} without one
     */
    private HttpResponse<InputStream> get(URI uri, Properties current) throws IOException {
        String resource = (current == null) ? null : current.getProperty(KEY_RESOURCE);
        URI target = uri;
        for (int redirects = 0; ; redirects++) {
            HttpRequest.Builder request = HttpRequest.newBuilder(target)
                    .timeout(ANSWER_TIMEOUT)
                    .header("User-Agent", USER_AGENT);
            if (target.toString().equals(resource)) {
                String etag = current.getProperty(KEY_ETAG);
                if (etag != null) {
                    request.header("If-None-Match", etag);
                }
                String lastModified = current.getProperty(KEY_LAST_MODIFIED);
                if (lastModified != null) {
                    request.header("If-Modified-Since", lastModified);
                }
            }
            HttpResponse<InputStream> response = send(uri, target, request.build());
            Optional<String> location = response.headers().firstValue("Location");
            if (!REDIRECTS.contains(response.statusCode()) || location.isEmpty()) {
                return response;
            }

            response.body().close();
            if (redirects == MAX_REDIRECTS) {
                throw new IOException("Downloading " + uri + " failed: more than " + MAX_REDIRECTS + " redirects");
            }
            target = redirect(uri, target, location.get());
        }
    }

    /** Where {@code target}'s redirect to {@code location} leads, if it may be followed. */
    private static URI redirect(URI uri, URI target, String location) throws IOException {
        URI next;
        try {
            next = target.resolve(location);
        } catch (IllegalArgumentException e) {
            throw new IOException("Downloading " + uri + " failed: " + target + " redirects to " + location
                    + ", which isn't a URL", e);
        }
        String scheme = (next.getScheme() == null) ? "" : next.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IOException("Downloading " + uri + " failed: " + target + " redirects to " + next
                    + ", which isn't http or https");
        }
        if (scheme.equals("http") && "https".equalsIgnoreCase(target.getScheme())) {
            throw new IOException("Downloading " + uri + " failed: " + target + " redirects from https to " + next);
        }

        return next;
    }

    private HttpResponse<InputStream> send(URI uri, URI target, HttpRequest request) throws IOException {
        try {
            return clients.apply(target).send(request, BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while downloading " + uri);
        } catch (IOException e) {
            throw new IOException("Downloading " + uri + " failed: " + e, e);
        }
    }

    /**
     * Remove what {@code dir} holds besides {@code file}'s version, the
     * record, the lock and the versions a running build leases: versions no
     * build reads any more, and what a download that was cut short left. A
     * file that can't go, as on Windows while another process reads it, goes
     * on a later resolution.
     */
    private void prune(Path dir, Path file) {
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                String name = entry.getFileName().toString();
                if (!entry.equals(file.getParent()) && !name.equals(CURRENT) && !name.equals(LOCK_FILE)
                        && !isLeased(entry)) {
                    deleteTree(entry);
                }
            }
        } catch (IOException e) {
            log.debug("Could not clean up " + dir + ": " + e);
        }
    }

    /**
     * Whether {@code entry} is a version that a running build leases: one
     * that pinned it, until its process ends. When that can't be told, it is.
     */
    private boolean isLeased(Path entry) {
        if (!Files.isDirectory(entry)) {
            return false;
        }

        try (Stream<Path> files = Files.list(entry)) {
            return files.map(file -> file.getFileName().toString())
                    .filter(name -> name.startsWith(LEASE_PREFIX))
                    .anyMatch(name -> running.test(name.substring(LEASE_PREFIX.length())));
        } catch (IOException e) {
            log.debug("Could not tell whether a build uses " + entry + ", so it stays: " + e);
            return true;
        }
    }

    /**
     * What names {@code process} in a lease: its id, and when it started, as
     * far as the system tells. Package-private for unit tests.
     */
    static String processId(ProcessHandle process) {
        return process.pid() + process.info().startInstant().map(start -> "-" + start.toEpochMilli()).orElse("");
    }

    /**
     * Whether the process that {@code id} names runs: one with its id, and,
     * when it names one, its start, so an id used again doesn't count.
     * Package-private for unit tests.
     */
    static boolean isRunning(String id) {
        String[] parts = id.split("-", 2);
        Optional<ProcessHandle> process;
        try {
            process = ProcessHandle.of(Long.parseLong(parts[0])).filter(ProcessHandle::isAlive);
        } catch (NumberFormatException e) {
            return false;
        }

        return process.isPresent() && (parts.length == 1 || processId(process.get()).equals(id));
    }

    private void deleteTree(Path root) throws IOException {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.debug("Could not delete " + path + ", which goes on a later download: " + e);
            }
        }
    }

    /** {@code uri}'s file, which must exist. */
    private static Path localFile(URI uri) throws IOException {
        Path file;
        try {
            file = Paths.get(uri);
        } catch (IllegalArgumentException | FileSystemNotFoundException e) {
            throw new IOException("Can't read " + uri + " as a local file: " + e.getMessage(), e);
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("Found no file at " + uri);
        }

        return file;
    }

    /** Fail unless {@code file} opens as a ZIP, which reads its central directory, at its end. */
    private static void requireZip(URI uri, Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            // Opened, so it's whole.
        } catch (ZipException e) {
            throw new IOException("Downloading " + uri + " failed: it isn't a ZIP or a JAR (" + e.getMessage() + ")",
                    e);
        }
    }

    private static Properties readCurrent(Path dir) throws IOException {
        Properties current = new Properties();
        Path file = dir.resolve(CURRENT);
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                current.load(in);
            }
        }
        return current;
    }

    /** The file {@code current} names, or {@code null} without one. */
    private static Path currentFile(Path dir, Properties current) {
        String sha256 = current.getProperty(KEY_SHA256);
        String fileName = current.getProperty(KEY_FILE);
        if (sha256 == null || fileName == null) {
            return null;
        }

        Path file = dir.resolve(sha256).resolve(fileName);
        return Files.isRegularFile(file) ? file : null;
    }

    /** Record the current download, through a file moved into place, so a crash can't leave half a record. */
    private static void writeCurrent(Path dir, URI uri, URI resource, String sha256, String fileName,
                                     HttpHeaders headers) throws IOException {
        Properties current = new Properties();
        current.setProperty(KEY_URL, uri.toString());
        current.setProperty(KEY_RESOURCE, resource.toString());
        current.setProperty(KEY_SHA256, sha256);
        current.setProperty(KEY_FILE, fileName);
        headers.firstValue("ETag").ifPresent(etag -> current.setProperty(KEY_ETAG, etag));
        headers.firstValue("Last-Modified").ifPresent(date -> current.setProperty(KEY_LAST_MODIFIED, date));
        Path temp = dir.resolve(CURRENT + ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                current.store(out, "The current download of " + uri);
            }
            Files.move(temp, dir.resolve(CURRENT), REPLACE_EXISTING, ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Run {@code section} on {@code dir} under its lock file, which other
     * processes take too, and on a monitor that this JVM's threads share: an
     * interned string, of which the JVM keeps one, which every class
     * loader's copy of this class shares.
     */
    private static Path withLock(Path dir, Section section) throws IOException {
        Path lockFile = dir.resolve(LOCK_FILE).toAbsolutePath().normalize();
        synchronized ((DistributionDownload.class.getName() + ":" + lockFile).intern()) {
            Files.createDirectories(dir);
            try (FileChannel channel = FileChannel.open(lockFile, CREATE, WRITE);
                 FileLock lock = channel.lock()) {
                return section.run(dir);
            }
        }
    }

    /**
     * A client through {@code proxy}, or directly without one, that leaves
     * redirects to {@link #get}, which picks the client for each hop.
     * Package-private for unit tests, which download through the same client.
     */
    static HttpClient client(InetSocketAddress proxy) {
        return HttpClient.newBuilder()
                .followRedirects(Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .proxy((proxy == null) ? HttpClient.Builder.NO_PROXY : java.net.ProxySelector.of(proxy))
                .build();
    }

    /**
     * The proxy the session's settings give for {@code uri}, its
     * {@code nonProxyHosts} included, or {@code null}. Credentials for it
     * aren't sent.
     */
    private static InetSocketAddress proxy(RepositorySystemSession session, URI uri, Log log) {
        if (session.getProxySelector() == null) {
            return null;
        }
        Proxy proxy = session.getProxySelector()
                .getProxy(new RemoteRepository.Builder("glassfish-distribution", "default", uri.toString()).build());
        if (proxy == null) {
            return null;
        }

        if (proxy.getAuthentication() != null) {
            log.warn("The proxy " + proxy.getHost() + ":" + proxy.getPort() + " for " + uri + " has credentials, "
                    + "which the download of a <distribution> <url> doesn't send");
        }
        return InetSocketAddress.createUnresolved(proxy.getHost(), proxy.getPort());
    }

    private static String megabytes(long bytes) {
        return Math.max(1, Math.round(bytes / (1024.0 * 1024.0))) + " MB";
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK has SHA-256", e);
        }
    }

    private static String sha256(byte[] bytes) {
        return hex(sha256().digest(bytes));
    }

    private static String hex(byte[] digest) {
        return String.format("%064x", new BigInteger(1, digest));
    }

    /** Work done on a URL's directory, while holding its lock. */
    @FunctionalInterface
    private interface Section {
        Path run(Path dir) throws IOException;
    }
}
