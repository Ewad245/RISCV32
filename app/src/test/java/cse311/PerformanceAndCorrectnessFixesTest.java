package cse311;

import cse311.Exception.MemoryAccessException;
import cse311.kernel.NonContiguous.paging.AddressSpace;
import cse311.kernel.NonContiguous.paging.ClockPolicy;
import cse311.kernel.NonContiguous.paging.DemandPager;
import cse311.kernel.NonContiguous.paging.PagedMemoryManager;
import cse311.kernel.contiguous.ContiguousMemoryManager;
import cse311.kernel.contiguous.FirstFitStrategy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PerformanceAndCorrectnessFixesTest {

    @Test
    void testContiguousMemoryTotalMemoryAndStateVersion() {
        int eightMb = 8 * 1024 * 1024;
        ContiguousMemoryManager cmm = new ContiguousMemoryManager(eightMb, new FirstFitStrategy());
        long initialVersion = cmm.getStateVersion();

        boolean allocated = cmm.allocateMemory(1, 4096);
        long afterAlloc = cmm.getStateVersion();

        cmm.freeMemory(1);
        long afterFree = cmm.getStateVersion();

        assertAll("contiguousMemoryVersioning",
            () -> assertEquals(eightMb, cmm.getTotalMemory(), "getTotalMemory must reflect configured RAM size"),
            () -> assertTrue(allocated, "Allocation should succeed"),
            () -> assertTrue(afterAlloc > initialVersion, "State version must advance on allocation"),
            () -> assertTrue(afterFree > afterAlloc, "State version must advance on free")
        );
    }

    @Test
    void testPagedMemoryStateVersionTracksAllocationsAndDecay() throws MemoryAccessException {
        PagedMemoryManager pmm = new PagedMemoryManager(64 * 1024);
        pmm.setPager(new DemandPager(pmm, new ClockPolicy(pmm.getTotalFrames())));
        long v0 = pmm.getStateVersion();

        AddressSpace as = pmm.createAddressSpace(1);
        pmm.switchTo(as);
        pmm.writeWord(0x1000, 0x12345678);
        long v1 = pmm.getStateVersion();

        pmm.decayHeat();
        long v2 = pmm.getStateVersion();

        // Decay until all heat reaches 0, then verify an idle decay does not advance stateVersion
        for (int i = 0; i < 200; i++) {
            pmm.decayHeat();
        }
        long coldVersion = pmm.getStateVersion();
        pmm.decayHeat();
        long afterIdleDecay = pmm.getStateVersion();

        assertAll("pagedMemoryVersioning",
            () -> assertTrue(v1 > v0, "State version must advance on allocation/access"),
            () -> assertTrue(v2 > v1, "State version must advance when heat decays"),
            () -> assertEquals(coldVersion, afterIdleDecay, "Idle heat decay should not bump stateVersion")
        );
    }

    @Test
    void testCpuCopyRegistersCopiesWithoutMutation() {
        RV32Cpu cpu = new RV32Cpu(new MemoryManager());
        int[] initial = new int[32];
        for (int i = 1; i < 32; i++) {
            initial[i] = i * 100;
        }
        cpu.setRegisters(initial);

        int[] copied = new int[32];
        cpu.copyRegisters(copied);

        assertAll("copyRegisters",
            () -> assertEquals(0, copied[0], "x0 should be 0"),
            () -> assertEquals(200, copied[2], "x2 should match"),
            () -> assertEquals(3100, copied[31], "x31 should match")
        );
    }
}
