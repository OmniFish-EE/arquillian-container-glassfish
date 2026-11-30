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
package ee.omnifish.arquillian.container.glassfish.pool;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static ee.omnifish.arquillian.container.glassfish.pool.PoolPaths.growLock;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * The pool's file locks. On Linux and macOS, closing any channel on a file
 * releases every lock the JVM holds on that file, including locks taken
 * through another channel (see {@link FileChannel}). A second channel opened
 * only to probe a slot lock this JVM holds would drop that lock when it
 * closes, and another JVM could then lease the slot.
 *
 * <p>Slot locks therefore all go through this registry, which keeps one
 * channel per lock file and is consulted before a channel is opened. A channel
 * is closed only while it holds its lock, the only lock the JVM can then hold
 * on that file, or right after {@code tryLock} found the file locked by
 * another process. After an {@link OverlappingFileLockException}, which means
 * a lock taken in this JVM outside the registry, the channel is kept, and the
 * next call for that file retries on it.
 *
 * <p>The JDK enters a lock in its table for the whole JVM before it asks the
 * OS for it, and removes it once the OS refused. So another class loader's
 * copy of this class, trying the same file at that moment, would get an
 * overlap for a lock nobody in this JVM holds. And closing a channel that
 * found the file locked by another process, right after another copy took
 * the lock, would release that lock. Every copy's attempt on a slot lock,
 * with the closing of its channel, therefore takes turns with the others'.
 *
 * <p>{@code grow.lock} is only held for short sections. Threads of this JVM
 * take turns before taking it, also those of another class loader's copy of
 * this class, as a Maven plugin and its build extension each have, so at most
 * one channel on it is open here.
 *
 * <p>The registry is static, so it covers one class loader's copy of the
 * pool; in a test JVM, that is all of it.
 */
final class PoolLocks {

    /** Work done while holding {@code grow.lock}. */
    @FunctionalInterface
    interface Section<T> {
        T run() throws IOException;
    }

    /** How often {@link #tryLockUnlessHeldElsewhere} tries again while this JVM holds the lock elsewhere. */
    private static final long RETRY_MILLIS = 50;

    private static final Object LOCK = new Object();

    /** Channels on slot lock files, by absolute path. Guarded by {@link #LOCK}. */
    private static final Map<Path, Channel> CHANNELS = new HashMap<>();

    private PoolLocks() {
    }

    /**
     * Lock {@code lockFile}, creating it if needed. Returns {@code null} when
     * the lock is busy, whether this JVM or another one holds it, or when the
     * file's directory is gone (a slot removed between a scan and this call).
     */
    static Held tryLock(Path lockFile) throws IOException {
        Path key = key(lockFile);
        synchronized (LOCK) {
            try {
                return lock(key, true) ? new Held(key) : null;
            } catch (NoSuchFileException e) {
                return null;
            }
        }
    }

    /**
     * Whether {@code lockFile} is locked, by this JVM or another one.
     * Read-only: a missing file is not busy, and is not created.
     */
    static boolean isBusy(Path lockFile) {
        Path key = key(lockFile);
        synchronized (LOCK) {
            try {
                if (!lock(key, false)) {
                    return true;
                }
            } catch (IOException e) {
                // Missing or unreadable, so nobody holds it either.
                return false;
            }
            unlock(key);
            return false;
        }
    }

    /**
     * Lock {@code lockFile} unless another JVM holds it, creating it if
     * needed. Returns {@code null} when another JVM holds it. When this
     * registry holds it already, the result shares that lock, which stays
     * held until both have been closed, in either order. When this JVM holds
     * it outside the registry, as another class loader's copy of this class
     * does, this waits up to {@code wait} for that lock to go, trying again
     * now and then, and holds it once it can. When this JVM still holds it
     * after {@code wait}, or the wait is interrupted, the result doesn't
     * {@linkplain Held#holdsLock hold the lock}, and closing it releases
     * nothing. Returns {@code null} too when the file's directory is gone.
     */
    static Held tryLockUnlessHeldElsewhere(Path lockFile, Duration wait) throws IOException {
        Path key = key(lockFile);
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            synchronized (LOCK) {
                Channel kept = CHANNELS.get(key);
                if (kept != null && kept.lock != null) {
                    kept.holders++;
                    return new Held(key);
                }
                try {
                    // A channel kept after an overlap tries again: whoever held the lock may have let go since.
                    if (lock(key, true)) {
                        return new Held(key);
                    }
                } catch (NoSuchFileException e) {
                    return null;
                }
                if (!CHANNELS.containsKey(key)) {
                    // Another JVM's lock, whose channel lock() let go.
                    return null;
                }
            }

            // Held in this JVM outside the registry. Waiting outside LOCK, so this copy's holders can let go.
            if (System.nanoTime() - deadline >= 0) {
                return Held.nothing();
            }
            try {
                Thread.sleep(RETRY_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Held.nothing();
            }
        }
    }

    /**
     * Run {@code section} holding {@code poolDir}'s {@code grow.lock}, which
     * serializes slot claims, and the publishing of the pool's description of
     * GlassFish Embedded, across JVMs.
     */
    static <T> T withGrowLock(Path poolDir, Section<T> section) throws IOException {
        Path key = key(growLock(poolDir));
        synchronized (turnsOf(key)) {
            try (FileChannel channel = FileChannel.open(key,
                    CREATE, READ, WRITE);
                 FileLock ignored = channel.lock()) {
                return section.run();
            }
        }
    }

    /**
     * Try to lock {@code key} for the registry, reusing a channel kept from an
     * earlier attempt. Returns {@code false} when the lock is busy. Caller
     * holds {@link #LOCK}.
     */
    private static boolean lock(Path key, boolean create) throws IOException {
        Channel kept = CHANNELS.get(key);
        if (kept != null && kept.lock != null) {
            return false;
        }

        FileChannel channel = (kept != null) ? kept.channel : open(key, create);
        synchronized (turnsOf(key)) {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                // Held in this JVM through a channel opened elsewhere. Closing ours
                // would release that lock as well, so keep it for the next attempt.
                CHANNELS.put(key, new Channel(channel, null));
                return false;
            } catch (IOException | RuntimeException e) {
                // No lock in this JVM is involved (that would have been an
                // OverlappingFileLockException), so the channel can go.
                CHANNELS.remove(key);
                closeQuietly(channel);
                throw e;
            }

            if (lock == null) {
                // Another JVM holds it. None of this JVM's channels does, or tryLock
                // would have thrown OverlappingFileLockException, and none can take
                // it before this one is closed, so closing is safe.
                CHANNELS.remove(key);
                closeQuietly(channel);
                return false;
            }
            CHANNELS.put(key, new Channel(channel, lock));
            return true;
        }
    }

    /** Release the registry's lock on {@code key}. Caller holds {@link #LOCK}. */
    private static void unlock(Path key) {
        Channel held = CHANNELS.remove(key);
        if (held != null) {
            // Closing releases the lock, the only one this JVM holds on the file.
            synchronized (turnsOf(key)) {
                closeQuietly(held.channel);
            }
        }
    }

    private static FileChannel open(Path key, boolean create) throws IOException {
        return create
                ? FileChannel.open(key, CREATE, READ, WRITE)
                : FileChannel.open(key, READ, WRITE);
    }

    /**
     * The monitor on which this JVM's threads take turns for {@code lockFile}:
     * an interned string, of which the JVM keeps one, which every class
     * loader's copy of this class shares.
     */
    private static Object turnsOf(Path lockFile) {
        return (PoolLocks.class.getName() + ":" + lockFile).intern();
    }

    private static Path key(Path file) {
        return file.toAbsolutePath().normalize();
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // The descriptor is released either way.
        }
    }

    /**
     * A slot lock this JVM holds; {@link #close} releases it, once every
     * holder it's shared with has closed theirs.
     */
    static final class Held implements AutoCloseable {

        private final Path key;
        private boolean released;

        private Held(Path key) {
            this.key = key;
        }

        /** A lock this JVM doesn't hold through it, so closing it releases nothing. */
        private static Held nothing() {
            Held nothing = new Held(null);
            nothing.released = true;
            return nothing;
        }

        /** Whether this holds the lock, or a share of it, until it's closed. */
        boolean holdsLock() {
            synchronized (LOCK) {
                return !released;
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                if (!released) {
                    released = true;
                    Channel held = CHANNELS.get(key);
                    if (held != null && --held.holders == 0) {
                        unlock(key);
                    }
                }
            }
        }
    }

    /**
     * A channel on a slot lock file, with its lock and how many {@link Held}s
     * share it, or no lock while kept after an overlap.
     */
    private static final class Channel {

        final FileChannel channel;
        final FileLock lock;
        int holders = 1;

        Channel(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }
    }
}
