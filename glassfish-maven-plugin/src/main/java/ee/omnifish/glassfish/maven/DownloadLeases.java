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

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Leases on the versions of a download as locks, which the file system
 * tells every build that shares the local repository about, also one in
 * another container, whose processes this one can't see. A build holds an
 * exclusive lock on a lease file of its own until its JVM ends, when the
 * system releases it; a lease file whose lock another process can take is
 * that of a build that ended.
 *
 * <p>A lease file is named after this JVM, by its process id and start, and
 * after this copy of the class, as both plugins' realms have one:
 * {@code .lease-<pid>-<start>-<random>}. This JVM never opens a lease file
 * that names it to check it: on Linux and macOS, closing any channel to a
 * file drops every lock the process holds on it. They're held while it runs
 * anyway. Should another container's JVM have the same id and start, it
 * keeps this one's leases too, which only keeps their versions longer.
 *
 * <p>On a file system without locks, the lease file stays, and since it
 * can't be told from a held one, so does its version.
 */
final class DownloadLeases implements DistributionDownload.Leases {

    /** This JVM, as its lease files name it. */
    static final String JVM = processId(ProcessHandle.current());

    /** This copy of the class in this JVM. */
    private static final String OWNER = JVM + "-" + UUID.randomUUID().toString().replace("-", "");

    /** The locks of this copy's leases, kept so they last as long as the JVM. */
    private static final Map<Path, FileLock> HELD = new ConcurrentHashMap<>();

    @Override
    public void take(Path version) throws IOException {
        Path lease = version.resolve(PREFIX + OWNER);
        if (HELD.containsKey(lease)) {
            return;
        }

        FileChannel channel = FileChannel.open(lease, CREATE, WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                HELD.put(lease, lock);
                return;
            }
        } catch (IOException e) {
            // No locks on this file system: the lease file stays, which keeps the version.
        }
        channel.close();
    }

    @Override
    public boolean isHeld(Path lease) {
        if (lease.getFileName().toString().startsWith(PREFIX + JVM + "-")) {
            // This JVM's: held while it runs, and opening it would drop its lock.
            return true;
        }

        try (FileChannel channel = FileChannel.open(lease, WRITE)) {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                return true;
            }

            lock.release();
            return false;
        } catch (NoSuchFileException e) {
            return false;
        } catch (OverlappingFileLockException | IOException e) {
            // Held in this JVM after all, or it can't be told, as without locks.
            return true;
        }
    }

    /** Release this copy's leases, as the end of the JVM does. Package-private for unit tests. */
    static void releaseAll() throws IOException {
        for (FileLock lock : HELD.values()) {
            lock.channel().close();
        }
        HELD.clear();
    }

    /**
     * What names {@code process} in a lease: its id, and when it started, as
     * far as the system tells, as an id may be used again.
     */
    static String processId(ProcessHandle process) {
        return process.pid() + process.info().startInstant().map(start -> "-" + start.toEpochMilli()).orElse("");
    }
}
