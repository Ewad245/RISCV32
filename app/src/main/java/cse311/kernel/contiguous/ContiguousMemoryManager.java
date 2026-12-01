package cse311.kernel.contiguous;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import cse311.MemoryManager;
import cse311.SimpleMemory;
import cse311.Exception.MemoryAccessException;

/**
 * Implements Contiguous Memory Allocation using Base/Limit registers.
 * Acts as the MemoryManager for the CPU in Contiguous Mode.
 */
@SuppressWarnings({
    "PMD.AvoidCatchingGenericException",
    "PMD.AvoidReassigningLoopVariables",
    "PMD.AvoidLiteralsInIfCondition"
})
public class ContiguousMemoryManager extends MemoryManager {

    private final int totalMemory;
    private AllocationStrategy allocator;
    private final AtomicLong stateVersion = new AtomicLong(1);

    // Simulates the Hardware Registers (Per-Core)
    private static class CpuContext {
        int baseRegister = 0;
        int limitRegister = 0;
        int currentPid = -1;
    }

    // Thread-local CPU hardware registers (Base/Limit) for zero-lock fast access
    private final ThreadLocal<CpuContext> fastContext = ThreadLocal.withInitial(CpuContext::new);

    // Track free and allocated blocks
    // Synchronized lists for thread safety during allocation/free/compact
    private List<MemoryBlock> freeList = new ArrayList<>();
    private List<ProcessBlock> allocatedList = new ArrayList<>();

    // Track PIDs that share another process's memory (CLONE_VM threads)
    // These should NOT free the underlying memory when they exit
    private final Set<Integer> sharedPids = new HashSet<>();

    private CpuContext getContext() {
        return fastContext.get();
    }

    public ContiguousMemoryManager(int totalMemory, AllocationStrategy allocator) {
        super(new SimpleMemory(totalMemory));
        this.totalMemory = totalMemory;
        this.allocator = allocator;
        freeList.add(new MemoryBlock(0, totalMemory));
    }

    public synchronized void setAllocationStrategy(AllocationStrategy newAllocator) {
        this.allocator = newAllocator;
        stateVersion.incrementAndGet();
        cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.INFO,
                "MemoryManager: Hot-swapped to " + newAllocator.getClass().getSimpleName() + ".");
    }

    public int getTotalMemory() {
        return totalMemory;
    }

    public long getStateVersion() {
        return stateVersion.get();
    }

    public synchronized AllocationStrategy getAllocationStrategy() {
        return allocator;
    }

    public int getLimitRegister() {
        return getContext().limitRegister;
    }

    /**
     * Switch hardware context (Base/Limit registers) to a specific process.
     */
    public void switchContext(int pid) {
        CpuContext ctx = getContext();
        ctx.currentPid = pid;
        // Load Base and Limit registers for the current process
        synchronized (this) {
            for (ProcessBlock pb : allocatedList) {
                if (pb.pid == pid) {
                    ctx.baseRegister = pb.start;
                    ctx.limitRegister = pb.size;
                    return;
                }
            }
        }
        // If kernel or not found, grant full access (or default to 0)
        ctx.baseRegister = 0;
        ctx.limitRegister = totalMemory;
    }

    /**
     * Translate Logical Address -> Physical Address
     */
    public int translate(int logicalAddr) throws MemoryAccessException {
        CpuContext ctx = fastContext.get();
        // Check Limit Register (Protection)
        if (logicalAddr >= ctx.limitRegister) {
            throw new MemoryAccessException(
                    String.format("Segmentation Fault: PID %d accessed 0x%08X (Limit: 0x%08X)",
                            ctx.currentPid, logicalAddr, ctx.limitRegister));
        }
        // Apply Relocation Register
        return ctx.baseRegister + logicalAddr;
    }

    // --- OVERRIDE MEMORY ACCESS METHODS ---
    // These intercept CPU requests and apply translation logic

    @Override
    public byte readByte(int va) throws MemoryAccessException {
        if (va >= 0x10000000) {
            return super.readByte(va);
        }
        int pa = translate(va);
        return super.readByte(pa);
    }

    @Override
    public void writeByte(int va, byte value) throws MemoryAccessException {
        if (va >= 0x10000000) {
            super.writeByte(va, value);
            return;
        }
        int pa = translate(va);
        super.writeByte(pa, value);
    }

    @Override
    public int readWord(int va) throws MemoryAccessException {
        if (va >= 0x10000000) {
            return super.readWord(va);
        }
        int pa = translate(va);
        return super.readWord(pa);
    }

    @Override
    public void writeWord(int va, int value) throws MemoryAccessException {
        if (va >= 0x10000000) {
            super.writeWord(va, value);
            return;
        }
        int pa = translate(va);
        super.writeWord(pa, value);
    }

    @Override
    public short readHalfWord(int va) throws MemoryAccessException {
        if (va >= 0x10000000) {
            return super.readHalfWord(va);
        }
        int pa = translate(va);
        return super.readHalfWord(pa);
    }

    @Override
    public void writeHalfWord(int va, short value) throws MemoryAccessException {
        if (va >= 0x10000000) {
            super.writeHalfWord(va, value);
            return;
        }
        int pa = translate(va);
        super.writeHalfWord(pa, value);
    }

    @Override
    public void writeByteToVirtualAddress(int va, byte value) throws MemoryAccessException {
        // Used by ElfLoader. It writes to "Logical Address".
        // We simply delegate to our translation logic.
        this.writeByte(va, value);
    }

    // --- ALLOCATION LOGIC (Managed by Coordinator) ---

    public synchronized boolean allocateMemory(int pid, int size) {
        // Use strategy (First/Best/Worst fit) to find a hole
        int startAddr = allocator.findRegion(freeList, size);

        if (startAddr == -1) {
            // Check for External Fragmentation
            int totalFree = freeList.stream().mapToInt(b -> b.size).sum();
            if (totalFree >= size) {
                cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.DEBUG,
                        "External Fragmentation detected. Compacting...");
                compact();
                startAddr = allocator.findRegion(freeList, size);
            }
        }

        if (startAddr != -1) {
            updateFreeList(startAddr, size);
            allocatedList.add(new ProcessBlock(pid, startAddr, size));
            stateVersion.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Copies the content of the parent's memory partition to the child's partition.
     * Essential for fork() implementation.
     */
    public synchronized boolean copyMemory(int parentPid, int childPid) {
        ProcessBlock parent = null;
        ProcessBlock child = null;

        // 1. Find the memory blocks for both processes
        for (ProcessBlock pb : allocatedList) {
            if (pb.pid == parentPid)
                parent = pb;
            if (pb.pid == childPid)
                child = pb;
        }

        if (parent == null || child == null) {
            cse311.Logger.FileLogger
                    .log(cse311.Logger.FileLogger.LogLevel.ERROR,
                            "Contiguous Copy Failed: PIDs not found (P:" + parentPid + ", C:" + childPid + ")");
            return false;
        }

        // 2. Access the physical RAM
        byte[] ram = this.getByteMemory();

        // 3. Determine safe copy size (prevent overflow if child < parent)
        // Note: Ideally child.size >= parent.size, but we use min() for safety.
        int bytesToCopy = Math.min(parent.size, child.size);

        // 4. Perform the physical copy
        try {
            System.arraycopy(ram, parent.start, ram, child.start, bytesToCopy);
            return true;
        } catch (Exception e) {
            cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.ERROR,
                    "Contiguous Copy Error: " + e.getMessage());
            return false;
        }
    }

    public synchronized void freeMemory(int pid) {
        // If this PID is a shared thread (CLONE_VM), just remove the alias
        // Do NOT free the physical memory — the parent still owns it
        if (sharedPids.remove(pid)) {
            allocatedList.removeIf(b -> b.pid == pid);
            stateVersion.incrementAndGet();
            return;
        }

        boolean removed = allocatedList.removeIf(b -> {
            if (b.pid == pid) {
                freeList.add(new MemoryBlock(b.start, b.size));
                return true;
            }
            return false;
        });
        mergeHoles();
        if (removed) {
            stateVersion.incrementAndGet();
        }
    }

    /**
     * Register a child PID to share the parent's memory block (for CLONE_VM).
     * The child gets the same Base/Limit registers but does NOT own the memory.
     */
    public synchronized void registerSharedBlock(int childPid, int parentPid) {
        for (ProcessBlock pb : allocatedList) {
            if (pb.pid == parentPid) {
                // Create an alias block pointing to the same physical region
                allocatedList.add(new ProcessBlock(childPid, pb.start, pb.size));
                sharedPids.add(childPid);
                stateVersion.incrementAndGet();
                return;
            }
        }
        cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.ERROR,
                "registerSharedBlock: Parent PID " + parentPid + " not found in allocatedList");
    }

    public synchronized void compact() {
        // Simple compaction: Move all allocated blocks to the start
        int currentPos = 0;

        // We need to move the actual bytes in physical memory!
        byte[] ram = this.getByteMemory(); // Access raw array from parent

        for (ProcessBlock pb : allocatedList) {
            if (pb.start != currentPos) {
                // Move data: copy pb.size bytes from pb.start to currentPos
                System.arraycopy(ram, pb.start, ram, currentPos, pb.size);
                pb.start = currentPos;
            }

            // Update registers for current context tracking this process
            CpuContext ctx = fastContext.get();
            if (ctx.currentPid == pb.pid) {
                ctx.baseRegister = pb.start;
                ctx.limitRegister = pb.size;
            }

            currentPos += pb.size;
        }

        // Update free list: One big hole at the end
        freeList.clear();
        if (currentPos < totalMemory) {
            freeList.add(new MemoryBlock(currentPos, totalMemory - currentPos));
        }
        stateVersion.incrementAndGet();
    }

    private void updateFreeList(int start, int size) {
        // Split the block used
        for (int i = 0; i < freeList.size(); i++) {
            MemoryBlock block = freeList.get(i);
            if (block.start == start) {
                if (block.size == size) {
                    freeList.remove(i); // Exact fit
                } else {
                    // Update block to remaining space
                    block.start += size;
                    block.size -= size;
                }
                break;
            }
        }
    }

    private void mergeHoles() {
        // Sort by address
        freeList.sort((a, b) -> Integer.compare(a.start, b.start));

        // Merge adjacent
        for (int i = 0; i < freeList.size() - 1; i++) {
            MemoryBlock current = freeList.get(i);
            MemoryBlock next = freeList.get(i + 1);

            if (current.start + current.size == next.start) {
                current.size += next.size;
                freeList.remove(i + 1);
                i--; // Retry this index
            }
        }
    }

    public synchronized List<ProcessBlock> getAllocatedBlocks() {
        return new ArrayList<>(allocatedList);
    }

    public synchronized List<MemoryBlock> getFreeBlocks() {
        return new ArrayList<>(freeList);
    }
}