/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool;

import static java.time.Duration.ZERO;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link PoolLocks}, checking from a second JVM ({@link ForeignJvm})
 * that the locks this JVM holds stay held.
 */
class PoolLocksTest {

    /**
     * Regression: probing a lock this JVM held opened a second channel and
     * closed it, which on Linux and macOS released the lock for other JVMs.
     */
    @Test
    void probeInTheHoldingJvmKeepsTheLock(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        try (PoolLocks.Held held = PoolLocks.tryLock(file)) {
            assertThat(held, notNullValue());
            assertThat(PoolLocks.isBusy(file), equalTo(true));
            assertThat(PoolLocks.tryLock(file), nullValue());
            assertThat(ForeignJvm.canLock(file), equalTo(false));
        }
        assertThat(PoolLocks.isBusy(file), equalTo(false));
        assertThat(ForeignJvm.canLock(file), equalTo(true));
    }

    @Test
    void lockHeldByAnotherJvmIsBusy(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        try (AutoCloseable foreign = ForeignJvm.hold(file)) {
            assertThat(PoolLocks.isBusy(file), equalTo(true));
            assertThat(PoolLocks.tryLock(file), nullValue());
        }
        try (PoolLocks.Held held = PoolLocks.tryLock(file)) {
            assertThat(held, notNullValue());
        }
    }

    /**
     * For the pool's automatic stop, which holds a slot's run lock while it
     * stops the slot, and leaves alone what a run in another JVM holds, and
     * only that.
     */
    @Test
    void onlyAnotherJvmsLockKeepsItFromBeingLockedUnlessHeldElsewhere(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        try (PoolLocks.Held held = PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO)) {
            assertThat(held, notNullValue());
            assertThat(ForeignJvm.canLock(file), equalTo(false));
        }
        assertThat(ForeignJvm.canLock(file), equalTo(true));

        // Held in this JVM: the result shares that lock, which stays held until both let go, in either order.
        PoolLocks.Held held = PoolLocks.tryLock(file);
        PoolLocks.Held shared = PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO);
        assertThat(shared, notNullValue());
        shared.close();
        assertThat(ForeignJvm.canLock(file), equalTo(false));

        shared = PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO);
        held.close();
        held.close();
        assertThat(ForeignJvm.canLock(file), equalTo(false));
        shared.close();
        assertThat(ForeignJvm.canLock(file), equalTo(true));

        try (AutoCloseable foreign = ForeignJvm.hold(file)) {
            assertThat(PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO), nullValue());
        }
    }

    @Test
    void missingLockFileIsNotBusyAndIsNotCreated(@TempDir Path tmp) {
        Path file = tmp.resolve("lock");
        assertThat(PoolLocks.isBusy(file), equalTo(false));
        assertThat(Files.exists(file), equalTo(false));
    }

    @Test
    void lockFileInAMissingDirectoryCannotBeLocked(@TempDir Path tmp) throws Exception {
        assertThat(PoolLocks.tryLock(tmp.resolve("removed-slot").resolve("lock")), nullValue());
    }

    /**
     * A lock this JVM took outside the registry makes {@code tryLock} throw
     * {@link java.nio.channels.OverlappingFileLockException}. The registry
     * must keep its channel, since closing it would release that lock, and
     * close it on a later call once the file is free.
     */
    @Test
    void overlapKeepsTheOtherChannelsLock(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock outside = channel.lock()) {
            assertThat(PoolLocks.isBusy(file), equalTo(true));
            assertThat(PoolLocks.tryLock(file), nullValue());
            assertThat(ForeignJvm.canLock(file), equalTo(false));
        }
        assertThat(PoolLocks.isBusy(file), equalTo(false));
        assertThat(ForeignJvm.canLock(file), equalTo(true));
    }

    /**
     * Regression: a Maven plugin and its build extension each have a copy of
     * this class, and on Ctrl+C, each copy's stop after the build probed a
     * slot's run lock, which a run in another JVM held, at the same moment.
     * The JDK enters a lock in its table for the whole JVM before it asks the
     * OS for it, so the one copy's attempt looked to the other like a lock
     * this JVM holds, and the stop stopped that run's slot.
     */
    @Test
    void anotherCopysAttemptIsNoLockOfThisJvm(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        ExecutorService probes = Executors.newFixedThreadPool(2);
        try (URLClassLoader copy = copyOfPoolLocks();
             AutoCloseable foreign = ForeignJvm.hold(file)) {
            Method copysProbe = declared(copy, "tryLockUnlessHeldElsewhere", Path.class, Duration.class);

            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> ours = probes.submit(locked(start, () -> PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO)));
            Future<Integer> theirs = probes.submit(locked(start, () -> copysProbe.invoke(null, file, ZERO)));
            start.countDown();

            assertThat(ours.get(), equalTo(0));
            assertThat(theirs.get(), equalTo(0));
        } finally {
            probes.shutdownNow();
        }
    }

    /**
     * Regression: after one probe found the lock held by another copy, as a
     * run of this JVM held it, every later probe said so too, without trying
     * again. So once that run had handed its slot back, and a run in another
     * JVM had taken it, a later stop after the build stopped that slot.
     */
    @Test
    void aLockAnotherCopyLetGoIsAskedForAgain(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        try (URLClassLoader copy = copyOfPoolLocks()) {
            AutoCloseable copysLock = (AutoCloseable) declared(copy, "tryLock", Path.class).invoke(null, file);
            try (PoolLocks.Held first = PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO)) {
                assertThat(first, notNullValue());
                assertThat(first.holdsLock(), equalTo(false));
            }
            copysLock.close();

            try (AutoCloseable foreign = ForeignJvm.hold(file)) {
                assertThat(PoolLocks.tryLockUnlessHeldElsewhere(file, ZERO), nullValue());
            }
        }
    }

    /**
     * While another copy holds the lock, as a run of this JVM that ends on
     * Ctrl+C does, the stop waits until it lets go, and then holds the lock
     * itself through the stop: a run in another JVM can't take the slot
     * meanwhile.
     */
    @Test
    void aLockAnotherCopyHoldsIsTakenOnceItLetsGo(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("lock");
        ExecutorService letGo = Executors.newSingleThreadExecutor();
        try (URLClassLoader copy = copyOfPoolLocks()) {
            AutoCloseable copysLock = (AutoCloseable) declared(copy, "tryLock", Path.class).invoke(null, file);
            letGo.submit(() -> {
                Thread.sleep(300);
                copysLock.close();
                return null;
            });

            try (PoolLocks.Held held = PoolLocks.tryLockUnlessHeldElsewhere(file, Duration.ofSeconds(10))) {
                assertThat(held.holdsLock(), equalTo(true));
                assertThat(ForeignJvm.canLock(file), equalTo(false));
            }
            assertThat(ForeignJvm.canLock(file), equalTo(true));
        } finally {
            letGo.shutdownNow();
        }
    }

    /** A copy of {@link PoolLocks} in a class loader of its own, as a Maven plugin's and its extension's are. */
    static URLClassLoader copyOfPoolLocks() {
        URL classes = PoolLocks.class.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader());
    }

    static Method declared(ClassLoader copy, String name, Class<?>... parameters) throws Exception {
        Method method = copy.loadClass(PoolLocks.class.getName()).getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    /** How many of a few thousand probes, from {@code start} on, said the lock was this JVM's to take. */
    private static Callable<Integer> locked(CountDownLatch start, Callable<Object> probe) {
        return () -> {
            start.await();
            int locked = 0;
            for (int i = 0; i < 5_000; i++) {
                Object held = probe.call();
                if (held != null) {
                    locked++;
                    ((AutoCloseable) held).close();
                }
            }
            return locked;
        };
    }
}
