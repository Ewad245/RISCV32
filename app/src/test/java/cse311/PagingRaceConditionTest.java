package cse311;

import cse311.kernel.NonContiguous.paging.AddressSpace;
import cse311.kernel.NonContiguous.paging.ClockPolicy;
import cse311.kernel.NonContiguous.paging.DemandPager;
import cse311.kernel.NonContiguous.paging.EagerPager;
import cse311.kernel.NonContiguous.paging.PagedMemoryManager;
import cse311.Exception.MemoryAccessException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class PagingRaceConditionTest {

    @Test
    void testConcurrentContextSwitchPaging() throws InterruptedException, MemoryAccessException {
        PagedMemoryManager mm = new PagedMemoryManager(128 * 1024);
        mm.setPager(new EagerPager(mm, new ClockPolicy(32)));

        AddressSpace as1 = mm.createAddressSpace(1);
        mm.switchTo(as1);
        mm.mapRegion(as1, 0x1000, 4096, true, true, false);
        mm.writeByte(0x1000, (byte) 0xAA);

        AddressSpace as2 = mm.createAddressSpace(2);
        mm.switchTo(as2);
        mm.mapRegion(as2, 0x1000, 4096, true, true, false);
        mm.writeByte(0x1000, (byte) 0xBB);

        mm.switchTo(as1);
        byte val1 = mm.readByte(0x1000);
        mm.switchTo(as2);
        byte val2 = mm.readByte(0x1000);

        final AtomicBoolean t1Failed = new AtomicBoolean(false);
        final CountDownLatch latch1 = new CountDownLatch(1);
        final CountDownLatch latch2 = new CountDownLatch(1);

        Thread t1 = new Thread(() -> {
            try {
                mm.switchTo(as1);
                latch1.countDown();
                latch2.await();

                byte val = mm.readByte(0x1000);
                if (val != (byte) 0xAA) {
                    t1Failed.set(true);
                }
            } catch (InterruptedException | MemoryAccessException e) {
                t1Failed.set(true);
                Thread.currentThread().interrupt();
            }
        });

        Thread t2 = new Thread(() -> {
            try {
                latch1.await();
                mm.switchTo(as2);
                latch2.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        t1.start();
        t2.start();
        t1.join();
        t2.join();

        assertAll("pagingConcurrencyChecks",
            () -> assertEquals((byte) 0xAA, val1, "AS 1 initial value should be 0xAA"),
            () -> assertEquals((byte) 0xBB, val2, "AS 2 initial value should be 0xBB"),
            () -> assertFalse(t1Failed.get(), "Race condition detected! T1 read AS 2's memory due to shared context.")
        );
    }

    @Test
    void testConcurrentTlbIsolationAcrossThreads() throws Exception {
        PagedMemoryManager mm = new PagedMemoryManager(128 * 1024);
        mm.setPager(new EagerPager(mm, new ClockPolicy(32)));

        AddressSpace as1 = mm.createAddressSpace(1);
        mm.switchTo(as1);
        mm.mapRegion(as1, 0x1000, 4096, true, true, false);
        mm.writeWord(0x1000, 0x11111111);

        AddressSpace as2 = mm.createAddressSpace(2);
        mm.switchTo(as2);
        mm.mapRegion(as2, 0x1000, 4096, true, true, false);
        mm.writeWord(0x1000, 0x22222222);

        final int iterations = 200;
        final CyclicBarrier barrier = new CyclicBarrier(2);
        final AtomicReference<String> failure = new AtomicReference<>();

        Thread t1 = new Thread(() -> {
            try {
                mm.switchTo(as1);
                for (int i = 0; i < iterations; i++) {
                    int expected = 0x11000000 | i;
                    mm.writeWord(0x1000, expected);
                    barrier.await();
                    int actual = mm.readWord(0x1000);
                    if (actual != expected) {
                        failure.compareAndSet(null,
                                String.format("T1 TLB corruption at iter %d: expected 0x%08X got 0x%08X", i, expected, actual));
                        break;
                    }
                    barrier.await();
                }
            } catch (InterruptedException e) {
                failure.compareAndSet(null, "T1 interrupted: " + e.getMessage());
                Thread.currentThread().interrupt();
            } catch (BrokenBarrierException | MemoryAccessException e) {
                failure.compareAndSet(null, "T1 exception: " + e.getMessage());
            }
        });

        Thread t2 = new Thread(() -> {
            try {
                mm.switchTo(as2);
                for (int i = 0; i < iterations; i++) {
                    int expected = 0x22000000 | i;
                    mm.writeWord(0x1000, expected);
                    barrier.await();
                    int actual = mm.readWord(0x1000);
                    if (actual != expected) {
                        failure.compareAndSet(null,
                                String.format("T2 TLB corruption at iter %d: expected 0x%08X got 0x%08X", i, expected, actual));
                        break;
                    }
                    barrier.await();
                }
            } catch (InterruptedException e) {
                failure.compareAndSet(null, "T2 interrupted: " + e.getMessage());
                Thread.currentThread().interrupt();
            } catch (BrokenBarrierException | MemoryAccessException e) {
                failure.compareAndSet(null, "T2 exception: " + e.getMessage());
            }
        });

        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);

        assertNull(failure.get(), "Per-core TLBs must isolate same-VA reads/writes across threads");
    }

    @Test
    void testCrossCoreTlbShootdownOnEviction() throws InterruptedException, MemoryAccessException {
        PagedMemoryManager mm = new PagedMemoryManager(16 * 4096);
        mm.setPager(new DemandPager(mm, new ClockPolicy(16)));

        AddressSpace as1 = mm.createAddressSpace(1);

        final CountDownLatch t1Warmed = new CountDownLatch(1);
        final CountDownLatch t2ShotDown = new CountDownLatch(1);
        final AtomicInteger t1InitialRead = new AtomicInteger(0);
        final AtomicInteger t1PostShootdownRead = new AtomicInteger(-1);
        final AtomicReference<String> threadError = new AtomicReference<>();

        Thread t1 = new Thread(() -> {
            try {
                mm.switchTo(as1);
                mm.writeWord(0x1000, 0xCAFEBABE);
                // Warm read TLB on T1 for VA 0x1000
                t1InitialRead.set(mm.readWord(0x1000));
                t1Warmed.countDown();
                t2ShotDown.await();

                // Without calling switchTo(), T1 reads VA 0x1000 again.
                // Cross-core TLB shootdown must invalidate T1's cached entry so DemandPager
                // allocates a fresh zero-filled frame instead of returning stale 0xCAFEBABE.
                t1PostShootdownRead.set(mm.readWord(0x1000));
            } catch (InterruptedException e) {
                threadError.set("T1 interrupted: " + e.getMessage());
                Thread.currentThread().interrupt();
            } catch (MemoryAccessException e) {
                threadError.set("T1 memory error: " + e.getMessage());
            }
        });

        Thread t2 = new Thread(() -> {
            try {
                t1Warmed.await();
                int vpn = AddressSpace.getVPN(0x1000);
                int oldFrame = as1.getFrameNumber(vpn);
                as1.unmapPage(vpn);
                mm.freeFrame(oldFrame); // triggers cross-core TLB shootdown
                t2ShotDown.countDown();
            } catch (InterruptedException e) {
                threadError.set("T2 interrupted: " + e.getMessage());
                Thread.currentThread().interrupt();
            }
        });

        t1.start();
        t2.start();
        t1.join(5000);
        t2.join(5000);

        assertAll("crossCoreShootdown",
            () -> assertNull(threadError.get(), "No exceptions expected during cross-core shootdown"),
            () -> assertEquals(0xCAFEBABE, t1InitialRead.get(), "T1 should read its own value before shootdown"),
            () -> assertEquals(0, t1PostShootdownRead.get(), "T1 must miss TLB after cross-core shootdown and read fresh zeroed page")
        );
    }
}
