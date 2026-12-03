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
import java.util.OptionalLong;
import java.util.Properties;
import java.util.function.Function;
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
 * with the validators the server sent for it. Every resolution of a URL in
 * one Maven invocation returns the same file, since the first one is pinned
 * in the session's data. So finding the install root and unpacking it read
 * the same bytes, also while another Maven downloads a newer nightly. A newer
 * download keeps the one it replaced, which such a Maven may still read, and
 * removes older ones.
 *
 * <p>A build asks the server once per URL, with a conditional GET. A
 * {@code 304}, or a {@code 200} with the same bytes, keeps the current file,
 * modification time included, so the staging's fingerprint doesn't change,
 * and the install isn't staged again. Offline, the current file is used
 * without asking.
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

    private static final String KEY_URL = "url";
    private static final String KEY_SHA256 = "sha256";
    private static final String KEY_FILE = "file";
    private static final String KEY_ETAG = "etag";
    private static final String KEY_LAST_MODIFIED = "lastModified";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    /** How long a server may take to answer, before its body. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(2);

    private static final String USER_AGENT = "glassfish-maven-plugin";

    private final Path cacheRoot;
    private final boolean offline;
    private final SessionData pins;
    private final Function<URI, HttpClient> clients;
    private final Log log;

    /** Downloads into the session's local repository, through the proxy its settings give, unless it's offline. */
    DistributionDownload(RepositorySystemSession session, Log log) {
        this(session.getLocalRepository().getBasedir().toPath().resolve(CACHE), session.isOffline(), session.getData(),
                uri -> client(proxy(session, uri, log)), log);
    }

    /** Package-private for unit tests, which download from a server of their own. */
    DistributionDownload(Path cacheRoot, boolean offline, SessionData pins, Function<URI, HttpClient> clients,
                         Log log) {
        this.cacheRoot = cacheRoot;
        this.offline = offline;
        this.pins = pins;
        this.clients = clients;
        this.log = log;
    }

    /**
     * The file {@code distribution}'s URL gives: a {@code file:} URL's own,
     * else its download, the one this session got first.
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
            pins.set(pin, file);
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

        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(ANSWER_TIMEOUT)
                .header("User-Agent", USER_AGENT);
        if (currentFile != null) {
            String etag = current.getProperty(KEY_ETAG);
            if (etag != null) {
                request.header("If-None-Match", etag);
            }
            String lastModified = current.getProperty(KEY_LAST_MODIFIED);
            if (lastModified != null) {
                request.header("If-Modified-Since", lastModified);
            }
        }
        HttpResponse<InputStream> response = send(uri, request.build());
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
            writeCurrent(dir, uri, sha256, fileName, response.headers());
            if (file.equals(currentFile)) {
                log.info(uri + " is unchanged, using the cached copy");
                return file;
            }

            log.info("Downloaded " + uri + " in " + Duration.ofNanos(System.nanoTime() - start).toSeconds() + " s");
            prune(dir, file, currentFile);
            return file;
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private HttpResponse<InputStream> send(URI uri, HttpRequest request) throws IOException {
        try {
            return clients.apply(uri).send(request, BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while downloading " + uri);
        } catch (IOException e) {
            throw new IOException("Downloading " + uri + " failed: " + e, e);
        }
    }

    /**
     * Remove what {@code dir} holds besides {@code file}, the {@code previous}
     * one, which a build that pinned it may still read, the record and the
     * lock: older downloads, and what a download that was cut short left. A
     * file that can't go, as on Windows while another build reads it, goes
     * on a later download.
     */
    private void prune(Path dir, Path file, Path previous) {
        List<Path> keep = Stream.of(file, previous)
                .filter(kept -> kept != null)
                .map(Path::getParent)
                .collect(Collectors.toList());
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                String name = entry.getFileName().toString();
                if (!keep.contains(entry) && !name.equals(CURRENT) && !name.equals(LOCK_FILE)) {
                    deleteTree(entry);
                }
            }
        } catch (IOException e) {
            log.debug("Could not clean up " + dir + ": " + e);
        }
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
    private static void writeCurrent(Path dir, URI uri, String sha256, String fileName, HttpHeaders headers)
            throws IOException {
        Properties current = new Properties();
        current.setProperty(KEY_URL, uri.toString());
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
     * A client that follows redirects, through {@code proxy}, or directly
     * without one. Package-private for unit tests, which download through
     * the same client.
     */
    static HttpClient client(InetSocketAddress proxy) {
        return HttpClient.newBuilder()
                .followRedirects(Redirect.NORMAL)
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
