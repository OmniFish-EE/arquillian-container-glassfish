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

import static java.net.HttpURLConnection.HTTP_OK;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Function;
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
 * {@code https} one is downloaded once per build, into {@link #DIRECTORY} in
 * the directory Maven runs in. Nothing is kept for later builds, so a build
 * on a nightly runs on that night's.
 *
 * <p>Each URL has a directory of its own there, named by the SHA-256 of the
 * URL, with its download under the URL's file name. The first resolution of
 * a URL in a Maven invocation downloads it, and records that in the
 * session's data, which every module shares, as both plugins do. So every
 * later one, finding the install root or unpacking it, gets the same file
 * without asking again. Staging counts a download by its content, so the
 * same bytes downloaded again, also by a build in a sibling module, don't
 * stage the install again.
 *
 * <p>Next to a download, {@link #CHECKSUM_SUFFIX} holds its SHA-256, as
 * {@code sha256sum} writes it, which the log also gives: a CI script can say
 * which GlassFish it tested. A {@code file:} URL's file gets none.
 *
 * <p>Redirects are followed one hop at a time, each through the proxy for its
 * own host. Offline, the file an earlier build left is used, if there's one.
 *
 * <p>Concurrency: the modules of a parallel build download a URL once, under
 * a monitor that the copies of this class in every class loader share. A
 * download goes to a file of its own, moved into place once it's whole, so
 * another Maven in the same directory, which shares its {@code target}, never
 * reads half of one.
 */
final class DistributionDownload {

    /** Where downloads go, in the directory Maven runs in. */
    static final String DIRECTORY = "target/glassfish-downloads";

    /** What a download's name gets, for the file with its SHA-256. */
    static final String CHECKSUM_SUFFIX = ".sha256";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    /** How long a server may take to answer, before its body. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(2);

    private static final String USER_AGENT = "glassfish-maven-plugin";

    private static final int MAX_REDIRECTS = 10;

    private static final List<Integer> REDIRECTS = List.of(301, 302, 303, 307, 308);

    private final Path directory;
    private final boolean offline;
    private final SessionData downloaded;
    private final Function<URI, HttpClient> clients;
    private final Log log;

    /**
     * Downloads into {@code executionRoot}'s {@link #DIRECTORY}, through the
     * proxy the session's settings give, unless it's offline.
     */
    DistributionDownload(RepositorySystemSession session, Path executionRoot, Log log) {
        this(executionRoot.resolve(DIRECTORY), session.isOffline(), session.getData(),
                uri -> client(proxy(session, uri, log)), log);
    }

    /**
     * Package-private for unit tests, which download from a server of their
     * own.
     *
     * @param downloaded the session's data, which records what this build downloaded
     * @param clients the client for a URI, through the proxy for its host
     */
    DistributionDownload(Path directory, boolean offline, SessionData downloaded, Function<URI, HttpClient> clients,
                         Log log) {
        this.directory = directory;
        this.offline = offline;
        this.downloaded = downloaded;
        this.clients = clients;
        this.log = log;
    }

    /** The file {@code distribution}'s URL gives: a {@code file:} URL's own, else its download, once per build. */
    Path resolve(DistributionCoord distribution) throws IOException {
        URI uri = URI.create(distribution.getUrl());
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return localFile(uri);
        }

        Path file = directory.resolve(hex(sha256().digest(uri.toString().getBytes(UTF_8))))
                .resolve(distribution.fileName()).toAbsolutePath().normalize();
        // An interned string, of which the JVM keeps one, which every class loader's copy of this class shares.
        String key = (DistributionDownload.class.getName() + ":" + file).intern();
        synchronized (key) {
            if (downloaded.get(key) == null) {
                fetch(uri, file);
                downloaded.set(key, file);
            }
        }

        return file;
    }

    /**
     * Download {@code uri} to {@code file}, or offline, use the one an earlier
     * build left there. Either way, its SHA-256 goes next to it, also when the
     * build before didn't write one.
     */
    private void fetch(URI uri, Path file) throws IOException {
        if (offline) {
            if (!Files.isRegularFile(file)) {
                throw new IOException("Offline, and no earlier build left a download of " + uri + " in " + directory
                        + "; build online, or give a file: URL or Maven coordinates");
            }

            MessageDigest digest = sha256();
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            String sha256 = hex(digest.digest());
            writeChecksum(file, sha256);
            log.info("Offline, using " + file + ", which an earlier build downloaded from " + uri + ", SHA-256 "
                    + sha256);
            return;
        }

        HttpResponse<InputStream> response = get(uri);
        try (InputStream body = response.body()) {
            if (response.statusCode() != HTTP_OK) {
                throw new IOException("Downloading " + uri + " failed: HTTP " + response.statusCode());
            }

            download(uri, response, body, file);
        }
    }

    /**
     * Download {@code body} to {@code file}. Anything but a ZIP, as which a
     * JAR counts too, fails, as for an error page or a cut-off download, and
     * leaves an earlier build's {@code file} as it was.
     */
    private void download(URI uri, HttpResponse<InputStream> response, InputStream body, Path file)
            throws IOException {
        OptionalLong length = response.headers().firstValueAsLong("Content-Length");
        log.info("Downloading " + uri + (length.isPresent() ? " (" + megabytes(length.getAsLong()) + ")" : ""));
        long start = System.nanoTime();
        Files.createDirectories(file.getParent());
        // Of its own, as another Maven in this directory may download it too; not a temporary file, whose
        // permissions the umask doesn't set.
        Path part = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".part");
        try {
            MessageDigest digest = sha256();
            long size = Files.copy(new DigestInputStream(body, digest), part);
            if (length.isPresent() && size != length.getAsLong()) {
                throw new IOException("Downloading " + uri + " failed: it ended after " + size + " of "
                        + length.getAsLong() + " bytes");
            }
            requireZip(uri, part);

            // An earlier build's SHA-256 goes first, so none is left next to bytes it doesn't describe.
            Files.deleteIfExists(checksumOf(file));
            Files.move(part, file, REPLACE_EXISTING, ATOMIC_MOVE);
            String sha256 = hex(digest.digest());
            writeChecksum(file, sha256);
            log.info("Downloaded " + uri + " in " + Duration.ofNanos(System.nanoTime() - start).toSeconds()
                    + " s, SHA-256 " + sha256);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** The file with {@code file}'s SHA-256. */
    static Path checksumOf(Path file) {
        return file.resolveSibling(file.getFileName() + CHECKSUM_SUFFIX);
    }

    /**
     * Write {@code sha256} next to {@code file}, as {@code sha256sum} does, so
     * {@code sha256sum -c} checks it in that directory. Moved into place, as
     * a download is, so it's never read half written.
     */
    private static void writeChecksum(Path file, String sha256) throws IOException {
        Path checksum = checksumOf(file);
        Path part = checksum.resolveSibling(checksum.getFileName() + "." + UUID.randomUUID() + ".part");
        try {
            Files.writeString(part, sha256 + "  " + file.getFileName() + "\n");
            Files.move(part, checksum, REPLACE_EXISTING, ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /**
     * GET {@code uri}, following its redirects one hop at a time, each
     * through the client for its own host, and so its proxy. A redirect from
     * {@code https} to {@code http} is refused, as the JDK's own following
     * does.
     */
    private HttpResponse<InputStream> get(URI uri) throws IOException {
        URI target = uri;
        for (int redirects = 0; ; redirects++) {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(ANSWER_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
                    .build();
            HttpResponse<InputStream> response = send(uri, target, request);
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
            // A query alone keeps the path, as RFC 3986 has it; URI.resolve, after RFC 2396, drops its last segment.
            next = location.startsWith("?") ? URI.create(target.toString().split("[?#]", 2)[0] + location)
                    : target.resolve(location);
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

    private static String hex(byte[] digest) {
        return String.format("%064x", new BigInteger(1, digest));
    }
}
