/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.glassfish.maven;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Leases as locks, which other processes see: the builds of other containers
 * share the file system, not the processes. A JVM of its own stands for such
 * a build.
 */
class DownloadLeasesTest {

    /** Locks {@code args[1]} and holds it, or with {@code try}, says whether another process holds it. */
    private static final String LOCKER = String.join("\n",
            "import java.nio.channels.*;",
            "import java.nio.file.*;",
            "class Locker {",
            "    public static void main(String[] args) throws Exception {",
            "        try (FileChannel channel = FileChannel.open(Paths.get(args[1]), StandardOpenOption.CREATE,",
            "                StandardOpenOption.WRITE)) {",
            "            FileLock lock = channel.tryLock();",
            "            System.out.println((lock == null) ? \"held\" : args[0].equals(\"try\") ? \"free\" : \"locked\");",
            "            if (args[0].equals(\"hold\")) {",
            "                Thread.sleep(120_000);",
            "            }",
            "        }",
            "    }",
            "}");

    @TempDir
    Path tmp;

    private final DownloadLeases leases = new DownloadLeases();

    /** So the temporary directory can go, also on Windows, which doesn't delete an open file. */
    @AfterEach
    void release() throws IOException {
        DownloadLeases.releaseAll();
    }

    /** A lease another process holds counts; once that process ends, it doesn't. */
    @Test
    void aLeaseCountsWhileItsProcessRuns() throws Exception {
        Path lease = tmp.resolve(DistributionDownload.Leases.PREFIX + "1-2-other");
        Process other = locker("hold", lease);
        try {
            assertThat(firstLine(other), equalTo("locked"));

            assertThat(leases.isHeld(lease), is(true));
        } finally {
            other.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
        }

        assertThat(leases.isHeld(lease), is(false));
    }

    /**
     * This JVM's lease counts without being opened, which on Linux and macOS
     * would drop its lock: another process still finds it held afterwards.
     */
    @Test
    void thisJvmsLeaseCountsAndKeepsItsLock() throws Exception {
        leases.take(tmp);
        leases.take(tmp);
        List<Path> taken = leaseFiles();
        assertThat(taken, hasSize(1));
        Path lease = taken.get(0);
        assertThat(lease.getFileName().toString(),
                startsWith(DistributionDownload.Leases.PREFIX + DownloadLeases.JVM + "-"));

        assertThat(leases.isHeld(lease), is(true));

        Process other = locker("try", lease);
        assertThat(firstLine(other), equalTo("held"));
        assertThat(other.waitFor(30, TimeUnit.SECONDS), is(true));
    }

    @Test
    void aMissingLeaseDoesNotCount() {
        assertThat(leases.isHeld(tmp.resolve(DistributionDownload.Leases.PREFIX + "1-2-gone")), is(false));
    }

    private List<Path> leaseFiles() throws IOException {
        try (Stream<Path> files = Files.list(tmp)) {
            return files.filter(file -> file.getFileName().toString().startsWith(DistributionDownload.Leases.PREFIX))
                    .collect(Collectors.toList());
        }
    }

    /** A JVM of its own that runs {@link #LOCKER} on {@code lease}. */
    private Process locker(String mode, Path lease) throws IOException {
        Path source = Files.writeString(tmp.resolve("Locker.java"), LOCKER);
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, source.toString(), mode, lease.toString())
                .redirectErrorStream(true)
                .start();
    }

    private static String firstLine(Process process) throws IOException {
        BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8));
        return out.readLine();
    }
}
