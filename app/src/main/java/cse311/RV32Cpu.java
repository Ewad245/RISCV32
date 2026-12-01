package cse311;

import java.util.Scanner;

import cse311.Exception.MemoryAccessException;

import java.util.HashMap;
import java.util.Map;

import cse311.kernel.process.Task;
import cse311.pipeline.PipelineRegisters;
import cse311.pipeline.HazardUnit;

@SuppressWarnings({
        "PMD.UnusedPrivateField",
        "PMD.UnusedPrivateMethod",
        "PMD.UnusedFormalParameter",
        "PMD.NonExhaustiveSwitch",
        "PMD.AvoidLiteralsInIfCondition",
        "PMD.AvoidCatchingGenericException",
        "PMD.PreserveStackTrace",
        "PMD.UseVarargs",
        "PMD.UnusedLocalVariable",
        "PMD.SystemPrintln"
})
public class RV32Cpu {

    public enum ExecutionMode {
        SINGLE_CYCLE,
        FIVE_STAGE_PIPELINE
    }


    private int cpuId;
    private int[] x = new int[32];
    private int lastPC = -1;

    // --- NEW: Datapath Latches (State for GUI) ---
    public int lastRs1Val;
    public int lastRs2Val;
    public int lastImmVal;
    public int lastAluResult;
    public int lastMemReadVal;
    public int lastMemWriteVal;
    public boolean aluSrcBSel; // 0 = Register, 1 = Immediate
    public boolean memWrite;
    public boolean regWrite;
    private int pc = 0;
    // private int[] instruction;
    private static final int INSTRUCTION_SIZE = 4; // 32-bit instructions
    private int lastInstructionSize = 4; // Tracks size of current instruction (2 for RVC, 4 for standard)

    // --- Execution Mode & 5-Stage Pipeline Latches ---
    private ExecutionMode executionMode = ExecutionMode.SINGLE_CYCLE;
    private boolean forwardingEnabled = true;

    private final cse311.pipeline.ExecutionTraceBuffer traceBuffer = new cse311.pipeline.ExecutionTraceBuffer();
    private final Map<Integer, java.util.concurrent.atomic.AtomicLong> hitCountMap = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean tracingEnabled = false;

    // --- L1 Cache Simulation ---
    private final cse311.pipeline.L1Cache iCache = new cse311.pipeline.L1Cache(64, 4, 64, 10);
    private final cse311.pipeline.L1Cache dCache = new cse311.pipeline.L1Cache(64, 4, 64, 10);
    private volatile boolean cacheSimulationEnabled = false;
    private int iCacheStallRemaining = 0;
    private int dCacheStallRemaining = 0;

    public cse311.pipeline.L1Cache getICache() { return iCache; }
    public cse311.pipeline.L1Cache getDCache() { return dCache; }
    public boolean isCacheSimulationEnabled() { return cacheSimulationEnabled; }
    public void setCacheSimulationEnabled(boolean enabled) {
        this.cacheSimulationEnabled = enabled;
        if (!enabled) {
            this.iCacheStallRemaining = 0;
            this.dCacheStallRemaining = 0;
        }
    }
    public boolean isICacheStalling() { return iCacheStallRemaining > 0; }
    public boolean isDCacheStalling() { return dCacheStallRemaining > 0; }

    public void setTracingEnabled(boolean enabled) {
        this.tracingEnabled = enabled;
    }

    public boolean isTracingEnabled() {
        return tracingEnabled;
    }

    private void recordHitCount(int targetPc) {
        java.util.concurrent.atomic.AtomicLong count = hitCountMap.get(targetPc);
        if (count == null) {
            count = hitCountMap.computeIfAbsent(targetPc, k -> new java.util.concurrent.atomic.AtomicLong(0));
        }
        count.incrementAndGet();
    }

    public final PipelineRegisters.IF_ID ifId = new PipelineRegisters.IF_ID();
    public final PipelineRegisters.ID_EX idEx = new PipelineRegisters.ID_EX();
    public final PipelineRegisters.EX_MEM exMem = new PipelineRegisters.EX_MEM();
    public final PipelineRegisters.MEM_WB memWb = new PipelineRegisters.MEM_WB();

    public cse311.pipeline.ExecutionTraceBuffer getTraceBuffer() {
        return traceBuffer;
    }

    public long getHitCount(int targetPc) {
        java.util.concurrent.atomic.AtomicLong count = hitCountMap.get(targetPc);
        return count != null ? count.get() : 0L;
    }

    public void clearHitCounts() {
        hitCountMap.clear();
    }

    // Pipeline Statistics
    private long pipelineClockCycles = 0;
    private long pipelineCommittedInstructions = 0;
    private long pipelineStalls = 0;
    private long pipelineFlushes = 0;
    private int lastCommittedPc = 0;

    public ExecutionMode getExecutionMode() { return executionMode; }
    public synchronized void setExecutionMode(ExecutionMode mode) {
        if (this.executionMode == mode) {
            return;
        }
        if (this.executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            try {
                drainPipeline();
            } catch (Exception ignored) {
                // Ignore exception during mode switch drain
            }
            if (this.lastCommittedPc != 0) {
                this.pc = this.lastCommittedPc;
            }
        } else {
            this.lastCommittedPc = this.pc;
        }
        this.executionMode = mode;
        flushPipeline();
    }

    public boolean isForwardingEnabled() { return forwardingEnabled; }

    public synchronized void flushPipeline() {
        iCacheStallRemaining = 0;
        dCacheStallRemaining = 0;
        if (ifId != null) ifId.flush();
        if (idEx != null) idEx.flush();
        if (exMem != null) exMem.flush();
        if (memWb != null) memWb.flush();
    }




    public void setForwardingEnabled(boolean enabled) { this.forwardingEnabled = enabled; }
    public long getPipelineClockCycles() { return pipelineClockCycles; }
    public long getPipelineCommittedInstructions() { return pipelineCommittedInstructions; }
    public long getPipelineStalls() { return pipelineStalls; }
    public long getPipelineFlushes() { return pipelineFlushes; }
    public double getIpc() {
        return pipelineClockCycles == 0 ? 0.0 : (double) pipelineCommittedInstructions / pipelineClockCycles;
    }


    // Privilege levels
    public static final int PRIVILEGE_USER = 0; // U-mode
    public static final int PRIVILEGE_SUPERVISOR = 1; // S-mode
    public static final int PRIVILEGE_MACHINE = 3; // M-mode

    // Current privilege level
    private int privilegeMode = PRIVILEGE_MACHINE; // Start in M-mode

    // For visualization
    private InstructionDecoded lastDecodedInstruction;

    // CSR addresses
    // Machine-level CSRs
    public static final int MSTATUS = 0x300; // Machine status register
    public static final int MISA = 0x301; // Machine ISA register
    public static final int MEDELEG = 0x302; // Machine exception delegation register
    public static final int MIDELEG = 0x303; // Machine interrupt delegation register
    public static final int MIE = 0x304; // Machine interrupt enable register
    public static final int MTVEC = 0x305; // Machine trap handler base address
    public static final int MEPC = 0x341; // Machine exception program counter
    public static final int MCAUSE = 0x342; // Machine trap cause
    public static final int MTVAL = 0x343; // Machine trap value
    public static final int MIP = 0x344; // Machine interrupt pending
    public static final int MHARTID = 0xF14; // Hardware Thread ID (Vendor-specific/Standard)

    // Supervisor-level CSRs
    public static final int SSTATUS = 0x100; // Supervisor status register
    public static final int SIE = 0x104; // Supervisor interrupt enable register
    public static final int STVEC = 0x105; // Supervisor trap handler base address
    public static final int SEPC = 0x141; // Supervisor exception program counter
    public static final int SCAUSE = 0x142; // Supervisor trap cause
    public static final int STVAL = 0x143; // Supervisor trap value
    public static final int SIP = 0x144; // Supervisor interrupt pending
    public static final int SATP = 0x180; // Supervisor address translation and protection

    // CSR access types
    private static final int CSR_READ_WRITE = 0b01;
    private static final int CSR_READ_SET = 0b10;
    private static final int CSR_READ_CLEAR = 0b11;

    // CSR registers map
    private Map<Integer, Integer> csrRegisters = new HashMap<>();

    private MemoryManager memory;
    private Scanner reader;
    private Thread cpuThread;
    private boolean running = false;
    private Thread inputThread;
    private InputThread input;

    // Track Current Task (for GUI/Observability)
    private volatile Task currentTask;

    // Fields to track system calls and exceptions for kernel integration
    private boolean lastInstructionWasEcall = false;
    private boolean exceptionOccurred = false;

    public RV32Cpu(MemoryManager memory) {
        this.memory = memory;
        input = new InputThread();

        // Initialize CSR registers
        initializeCSRs();
    }

    public void setId(int id) {
        this.cpuId = id;
        // Update MHARTID CSR
        csrRegisters.put(MHARTID, id);
        // Set Thread Pointer (x4) to cpuId
        // This is a common optimization (used in xv6) to quickly access per-cpu data
        x[4] = id;
    }

    /**
     * Initialize Control and Status Registers (CSRs) with default values
     */
    private void initializeCSRs() {
        // Machine-level CSRs
        csrRegisters.put(MISA, 0x40001108); // RV32I base ISA with M-mode, M-extension, and Zicsr
        csrRegisters.put(MSTATUS, 0x1800); // MPP (Machine Previous Privilege) set to M-mode
        csrRegisters.put(MEDELEG, 0x0); // No exception delegation
        csrRegisters.put(MIDELEG, 0x0); // No interrupt delegation
        csrRegisters.put(MIE, 0x0); // No interrupts enabled
        csrRegisters.put(MTVEC, 0x0); // Trap vector base address
        csrRegisters.put(MEPC, 0x0); // Exception program counter
        csrRegisters.put(MCAUSE, 0x0); // Trap cause
        csrRegisters.put(MTVAL, 0x0); // Trap value
        csrRegisters.put(MIP, 0x0); // No interrupts pending

        // Supervisor-level CSRs
        csrRegisters.put(SSTATUS, 0x0); // Supervisor status
        csrRegisters.put(SIE, 0x0); // No supervisor interrupts enabled
        csrRegisters.put(STVEC, 0x0); // Supervisor trap vector base address
        csrRegisters.put(SEPC, 0x0); // Supervisor exception program counter
        csrRegisters.put(SCAUSE, 0x0); // Supervisor trap cause
        csrRegisters.put(STVAL, 0x0); // Supervisor trap value
        csrRegisters.put(SIP, 0x0); // No supervisor interrupts pending
        csrRegisters.put(SATP, 0x0); // No address translation (bare mode)
    }

    /**
     * Read a CSR register value
     * 
     * @param csrAddress The CSR address
     * @return The CSR value, or 0 if the CSR is not accessible in the current
     *         privilege mode
     */
    private int readCSR(int csrAddress) {
        // Check if the CSR is accessible in the current privilege mode
        if (!isCSRAccessible(csrAddress)) {
            // For now, just return 0 instead of triggering exception to avoid recursion
            // In a real implementation, this would trigger an illegal instruction exception
            return 0;
        }

        // Return the CSR value, or 0 if not initialized
        return csrRegisters.getOrDefault(csrAddress, 0);
    }

    /**
     * Write a value to a CSR register
     * 
     * @param csrAddress The CSR address
     * @param value      The value to write
     * @param accessType The access type (CSR_READ_WRITE, CSR_READ_SET,
     *                   CSR_READ_CLEAR)
     * @return The previous CSR value, or 0 if the CSR is not accessible in the
     *         privilege mode
     */
    private int writeCSR(int csrAddress, int value, int accessType) {
        // Check if the CSR is accessible in the current privilege mode
        if (!isCSRAccessible(csrAddress)) {
            // For now, just return 0 instead of triggering exception to avoid recursion
            // In a real implementation, this would trigger an illegal instruction exception
            return 0;
        }

        // Get the current value
        int currentValue = csrRegisters.getOrDefault(csrAddress, 0);

        // Calculate the new value based on the access type
        int newValue;
        switch (accessType) {
            case CSR_READ_WRITE:
                newValue = value;
                break;
            case CSR_READ_SET:
                newValue = currentValue | value;
                break;
            case CSR_READ_CLEAR:
                newValue = currentValue & ~value;
                break;
            default:
                newValue = value;
        }

        // Update the CSR value
        csrRegisters.put(csrAddress, newValue);

        // Handle side effects of writing to certain CSRs
        handleCSRSideEffects(csrAddress, newValue, currentValue);

        return currentValue;
    }

    /**
     * Check if a CSR is accessible in the current privilege mode
     * 
     * @param csrAddress The CSR address
     * @return true if the CSR is accessible, false otherwise
     */
    private boolean isCSRAccessible(int csrAddress) {
        // Extract the privilege level from the CSR address (bits 9:8)
        int csrPrivilege = (csrAddress >> 8) & 0x3;

        // CSR is accessible if the current privilege level is >= the CSR privilege
        // level
        return privilegeMode >= csrPrivilege;
    }

    /**
     * Handle side effects of writing to certain CSRs
     * 
     * @param csrAddress The CSR address
     * @param newValue   The new CSR value
     * @param oldValue   The old CSR value
     */
    private void handleCSRSideEffects(int csrAddress, int newValue, int oldValue) {
        switch (csrAddress) {
            case MSTATUS:
                // Update SSTATUS when MSTATUS changes
                int sstatus = newValue & 0x000C0122; // Only copy relevant bits to SSTATUS
                csrRegisters.put(SSTATUS, sstatus);
                break;
            case SSTATUS:
                // Update MSTATUS when SSTATUS changes
                int mstatus = csrRegisters.getOrDefault(MSTATUS, 0); // Direct access to avoid recursion
                mstatus = (mstatus & ~0x000C0122) | (newValue & 0x000C0122);
                csrRegisters.put(MSTATUS, mstatus);
                break;
            case SATP:
                // Handle address translation mode changes
                // For now, we don't implement address translation
                break;
        }
    }

    public void setProgramCounterEntryPoint(int entryPoint) {
        this.pc = entryPoint;
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            this.lastCommittedPc = entryPoint;
            flushPipeline();
        }
    }


    public int getLastPC() {
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            if (memWb != null && memWb.valid && memWb.pc != 0) {
                return memWb.pc;
            }
            if (exMem != null && exMem.valid && exMem.pc != 0) {
                return exMem.pc;
            }
            if (idEx != null && idEx.valid && idEx.pc != 0) {
                return idEx.pc;
            }
            if (ifId != null && ifId.valid && ifId.pc != 0) {
                return ifId.pc;
            }
            if (lastPC != -1) {
                return lastPC;
            }
            if (lastCommittedPc != 0) {
                return lastCommittedPc;
            }
            return pc;
        }
        return lastPC;
    }

    public Task getCurrentTask() {
        return currentTask;
    }

    public void setCurrentTask(Task currentTask) {
        this.currentTask = currentTask;
    }

    // Methods needed by the kernel
    public void step() throws Exception {
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            // In pipeline mode, step() advances cycles until 1 instruction commits or max 10 cycles
            long initialCommitted = pipelineCommittedInstructions;
            int limit = 10;
            while (pipelineCommittedInstructions == initialCommitted && limit > 0) {
                clockTick();
                limit--;
            }
        } else {
            fetchExecuteCycle();
        }
    }

    public void stepCycle() throws Exception {
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            clockTick();
        } else {
            fetchExecuteCycle();
        }
    }

    /**
     * Executes one clock cycle of the 5-Stage RISC-V Pipeline.
     * Evaluates stages in reverse order: WB -> MEM -> EX -> ID -> IF,
     * with load-use hazard stall and branch flush handling.
     */
    public void clockTick() {
        clockTickInternal(false);
    }

    public void clockTickInternal(boolean isDrain) {
        pipelineClockCycles++;

        boolean branchTakenInEx = false;
        int branchTargetPc = 0;

        // Save initial ID and EX state before cycle execution to detect Load-Use hazards accurately
        boolean prevIdExMemRead = idEx.valid && idEx.memRead;
        int prevIdExRd = idEx.rd;

        int wbRd = 0;
        int wbVal = 0;

        // --- STAGE 5: WRITE-BACK (WB) ---
        if (memWb.valid) {
            if (memWb.regWrite && memWb.rd != 0) {
                wbRd = memWb.rd;
wbVal = memWb.memToReg ? memWb.memReadData : memWb.aluResult;
                x[wbRd] = wbVal;
                lastAluResult = wbVal;
                regWrite = true;
            }
            int instSize = memWb.instructionSize > 0 ? memWb.instructionSize : 4;
            lastCommittedPc = memWb.branchTaken ? memWb.targetPc : (memWb.pc + instSize);
            if (memWb.isEcall) {
                lastInstructionWasEcall = true;
                pc = lastCommittedPc;
                ifId.flush();
                idEx.flush();
                exMem.flush();
            }

            pipelineCommittedInstructions++;
            lastPC = memWb.pc;
            if (tracingEnabled) {
                int currentTid = (currentTask != null) ? currentTask.getId() : 0;
                traceBuffer.record(memWb.pc, memWb.instruction, memWb.aluResult, memWb.rd, memWb.regWrite, false, false, pipelineClockCycles, this.cpuId, currentTid);
                recordHitCount(memWb.pc);
            }
            memWb.valid = false;
        }

        // --- STAGE 4: MEMORY ACCESS (MEM) ---
        boolean dCacheStall = false;
        if (dCacheStallRemaining > 0) {
            dCacheStallRemaining--;
            dCacheStall = true;
            pipelineStalls++;
            memWb.valid = false;
        } else if (exMem.valid) {
            boolean isMemAccess = exMem.memRead || exMem.memWrite;
            int penalty = 0;
            if (cacheSimulationEnabled && isMemAccess && !isDrain) {
                penalty = dCache.access(exMem.aluResult, exMem.memWrite, pipelineClockCycles);
            }
            if (penalty > 0) {
                dCacheStallRemaining = penalty - 1;
                dCacheStall = true;
                pipelineStalls++;
                memWb.valid = false;
            } else {
                memWb.pc = exMem.pc;
                memWb.instruction = exMem.instruction;
                memWb.instructionSize = exMem.instructionSize;
                memWb.aluResult = exMem.aluResult;
                memWb.rd = exMem.rd;
                memWb.regWrite = exMem.regWrite;
                memWb.memToReg = exMem.memToReg;
                memWb.isEcall = exMem.isEcall;
                memWb.branchTaken = exMem.branchTaken;
                memWb.targetPc = exMem.targetPc;
                memWb.valid = true;


                if (exMem.memRead) {
                    try {
                        int addr = mapAddress(exMem.aluResult);
                        switch (exMem.func3) {
                            case 0b000: memWb.memReadData = memory.readByte(addr); break;
                            case 0b001: memWb.memReadData = memory.readHalfWord(addr); break;
                            case 0b010: memWb.memReadData = memory.readWord(addr); break;
                            case 0b100: memWb.memReadData = memory.readByte(addr) & 0xFF; break;
                            case 0b101: memWb.memReadData = memory.readHalfWord(addr) & 0xFFFF; break;
                            default: memWb.memReadData = memory.readWord(addr); break;
                        }
                        lastMemReadVal = memWb.memReadData;
                    } catch (Exception e) {
                        handleException(5, exMem.aluResult);
                    }
                } else if (exMem.memWrite) {
                    try {
                        int addr = mapAddressForWrite(exMem.aluResult);
                        switch (exMem.func3) {
                            case 0b000: memory.writeByte(addr, (byte) exMem.writeVal); break;
                            case 0b001: memory.writeHalfWord(addr, (short) exMem.writeVal); break;
                            case 0b010: memory.writeWord(addr, exMem.writeVal); break;
                            default: memory.writeWord(addr, exMem.writeVal); break;
                        }
                        lastMemWriteVal = exMem.writeVal;
                        memWrite = true;
                    } catch (Exception e) {
                        handleException(7, exMem.aluResult);
                    }
                }


                exMem.valid = false;
            }
        } else {
            memWb.valid = false;
        }

        if (!dCacheStall) {
            // --- STAGE 3: EXECUTE (EX) ---
            if (idEx.valid) {
                // Operand A Forwarding: check Stage 4 (currently in memWb) then Stage 5 (wbRd/wbVal)
                int opA = idEx.val1;
                if (forwardingEnabled && idEx.rs1 != 0) {
                    if (memWb.valid && memWb.regWrite && memWb.rd == idEx.rs1) {
                        opA = memWb.memToReg ? memWb.memReadData : memWb.aluResult;
                    } else if (wbRd != 0 && wbRd == idEx.rs1) {
                        opA = wbVal;
                    }
                }

                // Operand B Forwarding: check Stage 4 (currently in memWb) then Stage 5 (wbRd/wbVal)
                int opB = idEx.val2;
                if (forwardingEnabled && idEx.rs2 != 0) {
                    if (memWb.valid && memWb.regWrite && memWb.rd == idEx.rs2) {
                        opB = memWb.memToReg ? memWb.memReadData : memWb.aluResult;
                    } else if (wbRd != 0 && wbRd == idEx.rs2) {
                        opB = wbVal;
                    }
                }

                int aluB = idEx.aluSrcB ? idEx.imm : opB;
                int aluRes = 0;


                switch (idEx.opcode) {
                    case 0b0110011: // R-type (RV32I + RV32M)
                        switch (idEx.func3) {
                            case 0b000:
                                if (idEx.func7 == 0b0100000) { aluRes = opA - opB; }
                                else if (idEx.func7 == 0b0000001) { aluRes = opA * opB; } // MUL
                                else { aluRes = opA + opB; }
                                break;
                            case 0b001:
                                if (idEx.func7 == 0b0000001) { // MULH
                                    long a = opA; long b = opB;
                                    if ((a & 0x80000000L) != 0) a |= 0xFFFFFFFF00000000L;
                                    if ((b & 0x80000000L) != 0) b |= 0xFFFFFFFF00000000L;
                                    aluRes = (int) ((a * b) >> 32);
                                } else {
                                    aluRes = opA << (opB & 0x1F);
                                }
                                break;
                            case 0b010:
                                if (idEx.func7 == 0b0000001) { // MULHSU
                                    long a = opA; long b = Integer.toUnsignedLong(opB);
                                    if ((a & 0x80000000L) != 0) a |= 0xFFFFFFFF00000000L;
                                    aluRes = (int) ((a * b) >> 32);
                                } else {
                                    aluRes = (opA < opB) ? 1 : 0;
                                }
                                break;
                            case 0b011:
                                if (idEx.func7 == 0b0000001) { // MULHU
                                    long a = Integer.toUnsignedLong(opA); long b = Integer.toUnsignedLong(opB);
                                    aluRes = (int) ((a * b) >> 32);
                                } else {
                                    aluRes = (Integer.compareUnsigned(opA, opB) < 0) ? 1 : 0;
                                }
                                break;
                            case 0b100:
                                if (idEx.func7 == 0b0000001) { // DIV
                                    if (opB == 0) { aluRes = -1; }
                                    else if (opA == Integer.MIN_VALUE && opB == -1) { aluRes = Integer.MIN_VALUE; }
                                    else { aluRes = opA / opB; }
                                } else {
                                    aluRes = opA ^ opB;
                                }
                                break;
                            case 0b101:
                                if (idEx.func7 == 0b0100000) { aluRes = opA >> (opB & 0x1F); }
                                else if (idEx.func7 == 0b0000001) { // DIVU
                                    if (opB == 0) { aluRes = -1; }
                                    else { aluRes = Integer.divideUnsigned(opA, opB); }
                                } else { aluRes = opA >>> (opB & 0x1F); }
                                break;
                            case 0b110:
                                if (idEx.func7 == 0b0000001) { // REM
                                    if (opB == 0) { aluRes = opA; }
                                    else if (opA == Integer.MIN_VALUE && opB == -1) { aluRes = 0; }
                                    else { aluRes = opA % opB; }
                                } else {
                                    aluRes = opA | opB;
                                }
                                break;
                            case 0b111:
                                if (idEx.func7 == 0b0000001) { // REMU
                                    if (opB == 0) { aluRes = opA; }
                                    else { aluRes = Integer.remainderUnsigned(opA, opB); }
                                } else {
                                    aluRes = opA & opB;
                                }
                                break;
                        }
                        break;

                    case 0b0010011: // I-type ALU
                        switch (idEx.func3) {
                            case 0b000: aluRes = opA + aluB; break;
                            case 0b001: aluRes = opA << (aluB & 0x1F); break;
                            case 0b010: aluRes = (opA < aluB) ? 1 : 0; break;
                            case 0b011: aluRes = (Integer.compareUnsigned(opA, aluB) < 0) ? 1 : 0; break;
                            case 0b100: aluRes = opA ^ aluB; break;
                            case 0b101: aluRes = ((idEx.imm & 0xFE0) == 0x400) ? (opA >> (aluB & 0x1F)) : (opA >>> (aluB & 0x1F)); break;
                            case 0b110: aluRes = opA | aluB; break;
                            case 0b111: aluRes = opA & aluB; break;
                        }
                        break;

                    case 0b0000011: // LOAD
                    case 0b0100011: // STORE
                        aluRes = opA + idEx.imm;
                        break;
                    case 0b0110111: // LUI
                        aluRes = idEx.imm;
                        break;
                    case 0b0010111: // AUIPC
                        aluRes = idEx.pc + idEx.imm;
                        break;
                    case 0b1101111: // JAL
                        aluRes = idEx.pc + idEx.instructionSize;
                        branchTargetPc = idEx.pc + idEx.imm;
                        branchTakenInEx = true;
                        break;
                    case 0b1100111: // JALR
                        aluRes = idEx.pc + idEx.instructionSize;
                        branchTargetPc = (opA + idEx.imm) & ~1;
                        branchTakenInEx = true;
                        break;
                    case 0b1100011: // BRANCH
                        boolean cond = false;
                        switch (idEx.func3) {
                            case 0b000: cond = (opA == opB); break; // BEQ
                            case 0b001: cond = (opA != opB); break; // BNE
                            case 0b100: cond = (opA < opB); break;  // BLT
                            case 0b101: cond = (opA >= opB); break; // BGE
                            case 0b110: cond = (Integer.compareUnsigned(opA, opB) < 0); break; // BLTU
                            case 0b111: cond = (Integer.compareUnsigned(opA, opB) >= 0); break; // BGEU
                        }
                        if (cond) {
                            branchTargetPc = idEx.pc + idEx.imm;
                            branchTakenInEx = true;
                        }
                        break;
                    case 0b1110011: // SYSTEM / CSR
                        if (idEx.func3 != 0) {
                            int csrAddr = idEx.imm & 0xFFF;
                            int oldCsrValue = readCSR(csrAddr);
                            int newValue;

                            switch (idEx.func3) {
                                case 0b001: newValue = opA; break; // CSRRW
                                case 0b010: newValue = oldCsrValue | opA; break; // CSRRS
                                case 0b011: newValue = oldCsrValue & ~opA; break; // CSRRC
                                case 0b101: newValue = idEx.rs1; break; // CSRRWI
                                case 0b110: newValue = oldCsrValue | idEx.rs1; break; // CSRRSI
                                case 0b111: newValue = oldCsrValue & ~idEx.rs1; break; // CSRRCI
                                default: newValue = oldCsrValue; break;
                            }

                            csrRegisters.put(csrAddr, newValue);
                            if (csrAddr == MSTATUS || csrAddr == SSTATUS) {
                                handleCSRSideEffects(csrAddr, newValue, oldCsrValue);
                            }
                            aluRes = oldCsrValue;
                        }
                        break;
                    case 0x2F: // RV32A Atomic Instructions
                        InstructionDecoded atomicDec = decode(idEx.instruction);
                        executeAtomic(atomicDec, opA, opB);
                        aluRes = (idEx.rd != 0) ? x[idEx.rd] : 0;
                        break;
                }

                exMem.pc = idEx.pc;
                exMem.instruction = idEx.instruction;
                exMem.instructionSize = idEx.instructionSize;
                exMem.aluResult = aluRes;
                exMem.writeVal = opB;
                exMem.rd = idEx.rd;
                exMem.func3 = idEx.func3;
                exMem.regWrite = idEx.regWrite;
                exMem.memRead = idEx.memRead;
                exMem.memWrite = idEx.memWrite;
                exMem.memToReg = idEx.memToReg;
                exMem.isEcall = idEx.isEcall;
                exMem.branchTaken = branchTakenInEx;
                exMem.targetPc = branchTargetPc;
                exMem.valid = true;
                idEx.valid = false;

            } else {
                exMem.valid = false;
            }

            // Check for Load-Use Stall condition between instruction currently in IF/ID and the LOAD in EX
            boolean isLoadUseStall = false;
            if (prevIdExMemRead && prevIdExRd != 0 && ifId.valid) {
                int rs1 = (ifId.instruction >> 15) & 0x1F;
                int rs2 = (ifId.instruction >> 20) & 0x1F;
                if (prevIdExRd == rs1 || prevIdExRd == rs2) {
                    isLoadUseStall = true;
                }
            }

            if (isLoadUseStall) {
                // Insert 1-cycle bubble into ID/EX, freeze IF/ID and PC
                idEx.flush();
                pipelineStalls++;
            } else {
                // --- STAGE 2: INSTRUCTION DECODE (ID) ---
                if (ifId.valid) {
                    int inst = ifId.instruction;
                    int opcode = inst & 0x7F;
                    int rd = (inst >> 7) & 0x1F;
                    int func3 = (inst >> 12) & 0x7;
                    int rs1 = (inst >> 15) & 0x1F;
                    int rs2 = (inst >> 20) & 0x1F;
                    int func7 = (inst >> 25) & 0x7F;

                    int imm_i = (inst >> 20);
                    int imm_s = (((inst >> 25) << 5) | ((inst >> 7) & 0x1F));
                    imm_s = (imm_s << 20) >> 20;
                    int imm_b = (((inst >> 31) << 12) | ((inst >> 7) & 0x1) << 11 | ((inst >> 25) & 0x3F) << 5 | ((inst >> 8) & 0xF) << 1);
                    imm_b = (imm_b << 19) >> 19;
                    int imm_u = inst & 0xFFFFF000;
                    int imm_j = (((inst >> 31) << 20) | ((inst >> 12) & 0xFF) << 12 | ((inst >> 20) & 0x1) << 11 | ((inst >> 21) & 0x3FF) << 1);
                    imm_j = (imm_j << 11) >> 11;

                    idEx.pc = ifId.pc;
                    idEx.instruction = inst;
                    idEx.instructionSize = ifId.instructionSize;
                    idEx.rs1 = rs1;
                    idEx.rs2 = rs2;
                    idEx.rd = rd;
                    idEx.val1 = (wbRd != 0 && wbRd == rs1) ? wbVal : x[rs1];
                    idEx.val2 = (wbRd != 0 && wbRd == rs2) ? wbVal : x[rs2];
                    idEx.func3 = func3;
                    idEx.func7 = func7;
                    idEx.opcode = opcode;
                    idEx.valid = true;

                    // Reset control flags
                    idEx.regWrite = false; idEx.memRead = false; idEx.memWrite = false;
                    idEx.memToReg = false; idEx.aluSrcB = false; idEx.branch = false;
                    idEx.jump = false; idEx.isEcall = false;

                    switch (opcode) {
                        case 0b0110011: idEx.regWrite = true; idEx.imm = 0; break;
                        case 0b0010011: idEx.regWrite = true; idEx.aluSrcB = true; idEx.imm = imm_i; break;
                        case 0b0000011: idEx.regWrite = true; idEx.memRead = true; idEx.memToReg = true; idEx.aluSrcB = true; idEx.imm = imm_i; break;
                        case 0b0100011: idEx.memWrite = true; idEx.aluSrcB = true; idEx.imm = imm_s; break;
                        case 0b1100011: idEx.branch = true; idEx.imm = imm_b; break;
                        case 0b0110111: idEx.regWrite = true; idEx.aluSrcB = true; idEx.imm = imm_u; break;
                        case 0b0010111: idEx.regWrite = true; idEx.aluSrcB = true; idEx.imm = imm_u; break;
                        case 0b1101111: idEx.regWrite = true; idEx.jump = true; idEx.imm = imm_j; break;
                        case 0b1100111: idEx.regWrite = true; idEx.jump = true; idEx.aluSrcB = true; idEx.imm = imm_i; break;
                        case 0b1110011:
                            if (func3 == 0) {
                                idEx.isEcall = true;
                            } else {
                                idEx.regWrite = true;
                                idEx.imm = imm_i;
                            }
                            break;
                        case 0x2F:
                            idEx.regWrite = true;
                            idEx.imm = 0;
                            break;
                    }
                    ifId.valid = false;
                } else {
                    idEx.valid = false;
                }

                // --- STAGE 1: INSTRUCTION FETCH (IF) ---
                if (!isDrain && !lastInstructionWasEcall && !branchTakenInEx && !isLoadUseStall) {
                    if (iCacheStallRemaining > 0) {
                        iCacheStallRemaining--;
                        pipelineStalls++;
                        ifId.valid = false;
                    } else {
                        int currentFetchPc = pc;
                        int penalty = 0;
                        if (cacheSimulationEnabled) {
                            penalty = iCache.access(currentFetchPc, false, pipelineClockCycles);
                        }
                        if (penalty > 0) {
                            iCacheStallRemaining = penalty - 1;
                            pipelineStalls++;
                            ifId.valid = false;
                        } else {
                            try {
                                int inst = fetch();
                                ifId.pc = currentFetchPc;
                                ifId.instruction = inst;
                                ifId.instructionSize = lastInstructionSize;
                                ifId.valid = true;
                            } catch (Exception e) {
                                ifId.valid = false;
                            }
                        }
                    }
                }
            }
        }

        // Branch Flush Handling
        if (branchTakenInEx) {
            pc = branchTargetPc;
            ifId.flush();
            idEx.flush();
            pipelineFlushes++;
        }

        // Hardwired zero register x[0] must always be 0
        x[0] = 0;
    }

    public synchronized void drainPipeline() {
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            int maxDrainTicks = 10;
            while ((ifId.valid || idEx.valid || exMem.valid || memWb.valid) && maxDrainTicks > 0) {
                clockTickInternal(true);
                maxDrainTicks--;
                if (lastInstructionWasEcall || exceptionOccurred) {
                    break;
                }
            }
        }
    }

    public boolean isEcall() {
        // Check if the last instruction was an ecall
        boolean wasEcall = lastInstructionWasEcall;
        lastInstructionWasEcall = false; // Reset flag after checking
        return wasEcall;
    }

    public boolean isException() {
        // Check if an exception occurred
        boolean hadException = exceptionOccurred;
        exceptionOccurred = false; // Reset flag after checking
        return hadException;
    }

    /**
     * Reset system call and exception flags (useful for testing or initialization)
     */
    public void resetFlags() {
        lastInstructionWasEcall = false;
        exceptionOccurred = false;
    }

    public int[] getRegisters() {
        return x.clone(); // Return a copy to prevent external modification
    }

    /**
     * Copies all 32 general-purpose registers into the provided destination array
     * without heap allocation.
     */
    public void copyRegisters(int[] dest) {
        if (dest != null && dest.length >= 32) {
            System.arraycopy(this.x, 0, dest, 0, 32);
        }
    }

    public void setRegisters(int[] registers) {
        if (registers.length == 32) {
            System.arraycopy(registers, 0, this.x, 0, 32);
        }
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            flushPipeline();
        }
    }

    public int getProgramCounter() {
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE && lastCommittedPc != 0) {
            return lastCommittedPc;
        }
        return pc;
    }


    public void setProgramCounter(int pc) {
        this.pc = pc;
        if (executionMode == ExecutionMode.FIVE_STAGE_PIPELINE) {
            this.lastCommittedPc = pc;
            flushPipeline();
        }
    }



    public InstructionDecoded getLastDecodedInstruction() {
        if (lastDecodedInstruction == null && lastPC != -1 && memory != null) {
            try {
                int inst = memory.readWord(lastPC);
                lastDecodedInstruction = decode(inst);
            } catch (Exception ignored) {
                // Ignore decoding exception on disassembly preview
            }
        }
        return lastDecodedInstruction;
    }

    public void turnOn() {
        /*
         * this.cpuThread = new Thread(new Runnable() {
         * 
         * @Override
         * public void run() {
         * while (RV32iCpu.this.running) {
         * try {
         * // find13And12(memory.getByteMemory());
         * fetchExecuteCycle();
         * } catch (Exception e) {
         * // TODO Auto-generated catch block
         * e.printStackTrace();
         * }
         * }
         * }
         * });
         */

        inputThread = new Thread(() -> {
            input.getInput(memory);
        });
        inputThread.setDaemon(true);
        inputThread.start();
        this.running = true;
        // this.cpuThread.start();
    }

    private long cycleCount = 0;
    private static final java.util.concurrent.atomic.AtomicLong totalCycleCount = new java.util.concurrent.atomic.AtomicLong(0);

    public long getCycleCount() {
        return cycleCount;
    }

    public static long getTotalCycleCount() {
        return totalCycleCount.get();
    }

    public void fetchExecuteCycle() throws Exception {
        cycleCount++;
        if ((cycleCount & 0x3FF) == 0) {
            totalCycleCount.addAndGet(1024);
        }
        lastPC = pc;

        try {
            int instructionFetched = fetch();
            executeFast(instructionFetched);
            if (tracingEnabled) {
                int currentTid = (currentTask != null) ? currentTask.getId() : 0;
                int rd = 0;
                boolean isRegWrite = false;
                if ((instructionFetched & 0x3) == 0x3) {
                    int op = instructionFetched & 0x7F;
                    if (op == 0b0110011 || op == 0b0010011 || op == 0b0000011 ||
                        op == 0b1101111 || op == 0b1100111 || op == 0b0110111 ||
                        op == 0b0010111 || op == 0b0101111) {
                        rd = (instructionFetched >> 7) & 0x1F;
                        isRegWrite = (rd != 0);
                    }
                }
                int resultVal = (rd != 0) ? x[rd] : lastAluResult;
                traceBuffer.record(lastPC, instructionFetched, resultVal, rd, isRegWrite, false, memWrite, cycleCount, this.cpuId, currentTid);
                recordHitCount(lastPC);
            }
        } catch (MemoryAccessException e) {
            handleException(7, pc - lastInstructionSize);
        } catch (Exception e) {
            handleException(2, pc - lastInstructionSize);
            cse311.Logger.FileLogger.log(e);
        }
    }



    public synchronized int runBatch(int maxInstructions) throws Exception {
        int executed = 0;
        if (executionMode == ExecutionMode.SINGLE_CYCLE) {
            while (executed < maxInstructions) {
                fetchExecuteCycle();
                executed++;
                if (lastInstructionWasEcall || exceptionOccurred) {
                    break;
                }
            }
        } else {
            while (executed < maxInstructions) {
                step();
                executed++;
                if (lastInstructionWasEcall || exceptionOccurred) {
                    break;
                }
            }
            if (!lastInstructionWasEcall && !exceptionOccurred) {
                drainPipeline();
            }
        }
        return executed;
    }





    /**
     * Expose the handleException method for testing
     * 
     * @param cause The exception cause
     * @param tval  The trap value
     */
    public void handleException(int cause, int tval) {
        // Set exception flag for kernel integration
        exceptionOccurred = true;

        // Directly implement exception handling here to avoid recursive call
        // Check if the exception should be delegated to S-mode
        boolean delegate = false;
        if (privilegeMode < PRIVILEGE_MACHINE) {
            int medeleg = csrRegisters.getOrDefault(MEDELEG, 0); // Direct access to avoid recursion
            delegate = ((medeleg >> cause) & 1) == 1;
        }

        if (delegate && privilegeMode == PRIVILEGE_USER) {
            // Delegate to S-mode
            // Save current PC to SEPC
            csrRegisters.put(SEPC, pc);

            // Set SCAUSE to the exception cause
            csrRegisters.put(SCAUSE, cause);

            // Set STVAL to the trap value
            csrRegisters.put(STVAL, tval);

            // Update SSTATUS SPP field to the current privilege mode
            int sstatus = csrRegisters.getOrDefault(SSTATUS, 0); // Direct access to avoid recursion
            sstatus = (sstatus & ~0x100) | ((privilegeMode & 0x1) << 8);
            csrRegisters.put(SSTATUS, sstatus);

            // Set privilege mode to S-mode
            privilegeMode = PRIVILEGE_SUPERVISOR;

            // Jump to the trap handler address in STVEC
            pc = csrRegisters.getOrDefault(STVEC, 0) & ~0x3; // Clear mode bits
        } else {
            // Handle in M-mode
            // Save current PC to MEPC
            csrRegisters.put(MEPC, pc);

            // Set MCAUSE to the exception cause
            csrRegisters.put(MCAUSE, cause);

            // Set MTVAL to the trap value
            csrRegisters.put(MTVAL, tval);

            // Update MSTATUS MPP field to the current privilege mode
            int mstatus = csrRegisters.getOrDefault(MSTATUS, 0); // Direct access to avoid recursion
            mstatus = (mstatus & ~0x1800) | (privilegeMode << 11);
            csrRegisters.put(MSTATUS, mstatus);

            // Set privilege mode to M-mode
            privilegeMode = PRIVILEGE_MACHINE;

            // Jump to the trap handler address in MTVEC
            pc = csrRegisters.getOrDefault(MTVEC, 0) & ~0x3; // Clear mode bits
        }
    }

    /**
     * Return from an exception/interrupt (MRET or SRET instruction)
     * 
     * @param fromMode The privilege mode returning from (PRIVILEGE_MACHINE or
     *                 PRIVILEGE_SUPERVISOR)
     */
    private void returnFromException(int fromMode) {
        if (fromMode == PRIVILEGE_MACHINE) {
            // MRET instruction
            // Get the previous privilege mode from MSTATUS.MPP
            int mstatus = csrRegisters.getOrDefault(MSTATUS, 0); // Direct access to avoid recursion
            int prevMode = (mstatus >> 11) & 0x3;

            // Set the privilege mode to the previous mode
            privilegeMode = prevMode;

            // Update MSTATUS
            // Clear MPP (set it to U-mode)
            mstatus = mstatus & ~0x1800;
            // Set MIE to the value of MPIE
            mstatus = (mstatus & ~0x8) | (((mstatus >> 7) & 0x1) << 3);
            // Set MPIE to 1
            mstatus = mstatus | 0x80;
            csrRegisters.put(MSTATUS, mstatus);

            // Set PC to the value in MEPC
            pc = csrRegisters.getOrDefault(MEPC, 0); // Direct access to avoid recursion
        } else if (fromMode == PRIVILEGE_SUPERVISOR) {
            // SRET instruction
            // Get the previous privilege mode from SSTATUS.SPP
            int sstatus = csrRegisters.getOrDefault(SSTATUS, 0); // Direct access to avoid recursion
            int prevMode = ((sstatus >> 8) & 0x1) == 1 ? PRIVILEGE_SUPERVISOR : PRIVILEGE_USER;

            // Set the privilege mode to the previous mode
            privilegeMode = prevMode;

            // Update SSTATUS
            // Clear SPP
            sstatus = sstatus & ~0x100;
            // Set SIE to the value of SPIE
            sstatus = (sstatus & ~0x2) | (((sstatus >> 5) & 0x1) << 1);
            // Set SPIE to 1
            sstatus = sstatus | 0x20;
            csrRegisters.put(SSTATUS, sstatus);

            // Set PC to the value in SEPC
            pc = csrRegisters.getOrDefault(SEPC, 0); // Direct access to avoid recursion
        }
    }

    // --- Breakpoints ---
    private final java.util.Set<Integer> breakpoints = new java.util.HashSet<>();

    private boolean hasBreakpoints = false;

    public void addBreakpoint(int addr) {
        breakpoints.add(addr);
        hasBreakpoints = true;
    }

    public void removeBreakpoint(int addr) {
        breakpoints.remove(addr);
        hasBreakpoints = !breakpoints.isEmpty();
    }

    public void toggleBreakpoint(int addr) {
        if (breakpoints.contains(addr)) {
            breakpoints.remove(addr);
        } else {
            breakpoints.add(addr);
        }
        hasBreakpoints = !breakpoints.isEmpty();
    }

    public boolean hasBreakpoint(int addr) {
        return breakpoints.contains(addr);
    }

    private int fetch() throws MemoryAccessException {
        // Check for Breakpoint BEFORE fetch
        if (hasBreakpoints && breakpoints.contains(pc)) {
            throw new cse311.Exception.BreakpointException("Breakpoint hit at " + Integer.toHexString(pc));
        }

        try {
            // Fast Path: Aligned 32-bit instruction fetch
            if ((pc & 0x3) == 0) {
                int instruction = memory.readWord(pc);
                if ((instruction & 0x3) != 0x3) {
                    // Compressed (16-bit) instruction on 32-bit boundary
                    int lower16 = instruction & 0xFFFF;
                    int decompressed = RVCDecompressor.decompress(lower16);
                    lastInstructionSize = 2;
                    pc += 2;
                    return decompressed;
                }
                lastInstructionSize = 4;
                pc += INSTRUCTION_SIZE;
                return instruction;
            }

            // Fallback Path: Unaligned or byte-by-byte instruction fetch
            byte byte0 = memory.readByte(pc);
            byte byte1 = memory.readByte(pc + 1);
            int lower16 = ((byte1 & 0xFF) << 8) | (byte0 & 0xFF);

            if ((lower16 & 0x3) != 0x3) {
                // --- COMPRESSED (16-bit) instruction ---
                int instruction = RVCDecompressor.decompress(lower16);
                lastInstructionSize = 2;
                pc += 2;
                return instruction;
            } else {
                // --- STANDARD (32-bit) instruction ---
                byte byte2 = memory.readByte(pc + 2);
                byte byte3 = memory.readByte(pc + 3);

                int instruction = ((byte3 & 0xFF) << 24)
                        | ((byte2 & 0xFF) << 16)
                        | ((byte1 & 0xFF) << 8)
                        | (byte0 & 0xFF);

                lastInstructionSize = 4;
                pc += INSTRUCTION_SIZE;
                return instruction;
            }
        } catch (cse311.Exception.BreakpointException e) {
            throw e;
        } catch (Exception e) {
            throw new MemoryAccessException("Failed to fetch instruction at PC: " + pc);
        }
    }

    private final InstructionDecoded reusableDecoded = new InstructionDecoded();

    private InstructionDecoded decode(int instructionInt) {
        InstructionDecoded instruction = reusableDecoded;

        // Extract instruction fields based on RISC-V RV32I format
        int opcode = instructionInt & 0x7F; // bits 0-6
        instruction.setOpcode(opcode);
        int rd = (instructionInt >> 7) & 0x1F; // bits 7-11
        instruction.setRd(rd);
        int func3 = (instructionInt >> 12) & 0x7; // bits 12-14
        instruction.setFunc3(func3);
        int rs1 = (instructionInt >> 15) & 0x1F; // bits 15-19
        instruction.setRs1(rs1);
        int rs2 = (instructionInt >> 20) & 0x1F; // bits 20-24
        instruction.setRs2(rs2);
        int func7 = (instructionInt >> 25) & 0x7F; // bits 25-31
        instruction.setFunc7(func7);

        // Immediate values for different instruction formats
        // I-type: Sign extended 12-bit immediate
        int imm_i = ((instructionInt >> 20) << 20) >> 20;
        instruction.setImm_i(imm_i);

        // S-type: Sign extended 12-bit immediate
        int imm_s = (((instructionInt >> 25) << 5) | ((instructionInt >> 7) & 0x1F));
        imm_s = (imm_s << 20) >> 20; // Sign extend
        instruction.setImm_s(imm_s);

        // B-type: Sign extended 13-bit immediate
        int imm_b = (((instructionInt >> 31) << 12) // imm[12]
                |
                ((instructionInt >> 7) & 0x1) << 11) // imm[11]
                |
                ((instructionInt >> 25) & 0x3F) << 5 // imm[10:5]
                |
                ((instructionInt >> 8) & 0xF) << 1; // imm[4:1]
        imm_b = (imm_b << 19) >> 19; // Sign extend
        instruction.setImm_b(imm_b);

        // U-type: 20-bit immediate, shifted left by 12
        int imm_u = instructionInt & 0xFFFFF000;
        instruction.setImm_u(imm_u);

        // J-type: Sign extended 21-bit immediate
        int imm_j = (((instructionInt >> 31) << 20) // imm[20]
                |
                ((instructionInt >> 12) & 0xFF) << 12 // imm[19:12]
                |
                ((instructionInt >> 20) & 0x1) << 11 // imm[11]
                |
                ((instructionInt >> 21) & 0x3FF) << 1); // imm[10:1]
        imm_j = (imm_j << 11) >> 11; // Sign extend
        instruction.setImm_j(imm_j);
        return instruction;
    }

    private void executeFast(int inst) {
        int opcode = inst & 0x7F;
        int rd = (inst >> 7) & 0x1F;
        int func3 = (inst >> 12) & 0x7;
        int rs1 = (inst >> 15) & 0x1F;
        int rs2 = (inst >> 20) & 0x1F;
        int func7 = (inst >> 25) & 0x7F;

        switch (opcode) {
            case 0b0110011: { // R-type
                int val1 = x[rs1];
                int val2 = x[rs2];
                switch (func3) {
                    case 0b000:
                        if (func7 == 0) { x[rd] = val1 + val2; }
                        else if (func7 == 0b0100000) { x[rd] = val1 - val2; }
                        else if (func7 == 0b0000001) { x[rd] = val1 * val2; }
                        else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b001:
                        if (func7 == 0) { x[rd] = val1 << (val2 & 0x1F); }
                        else if (func7 == 0b0000001) {
                            long a = val1; long b = val2;
                            if ((a & 0x80000000L) != 0) a |= 0xFFFFFFFF00000000L;
                            if ((b & 0x80000000L) != 0) b |= 0xFFFFFFFF00000000L;
                            x[rd] = (int) ((a * b) >> 32);
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b010:
                        if (func7 == 0) { x[rd] = (val1 < val2) ? 1 : 0; }
                        else if (func7 == 0b0000001) {
                            long a = val1; long b = Integer.toUnsignedLong(val2);
                            if ((a & 0x80000000L) != 0) a |= 0xFFFFFFFF00000000L;
                            x[rd] = (int) ((a * b) >> 32);
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b011:
                        if (func7 == 0) { x[rd] = (Integer.compareUnsigned(val1, val2) < 0) ? 1 : 0; }
                        else if (func7 == 0b0000001) {
                            long a = Integer.toUnsignedLong(val1); long b = Integer.toUnsignedLong(val2);
                            x[rd] = (int) ((a * b) >> 32);
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b100:
                        if (func7 == 0) { x[rd] = val1 ^ val2; }
                        else if (func7 == 0b0000001) {
                            if (val2 == 0) { x[rd] = -1; }
                            else if (val1 == Integer.MIN_VALUE && val2 == -1) { x[rd] = Integer.MIN_VALUE; }
                            else { x[rd] = val1 / val2; }
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b101:
                        if (func7 == 0) { x[rd] = val1 >>> (val2 & 0x1F); }
                        else if (func7 == 0b0100000) { x[rd] = val1 >> (val2 & 0x1F); }
                        else if (func7 == 0b0000001) {
                            if (val2 == 0) { x[rd] = -1; }
                            else { x[rd] = Integer.divideUnsigned(val1, val2); }
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b110:
                        if (func7 == 0) { x[rd] = val1 | val2; }
                        else if (func7 == 0b0000001) {
                            if (val2 == 0) { x[rd] = val1; }
                            else if (val1 == Integer.MIN_VALUE && val2 == -1) { x[rd] = 0; }
                            else { x[rd] = val1 % val2; }
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                    case 0b111:
                        if (func7 == 0) { x[rd] = val1 & val2; }
                        else if (func7 == 0b0000001) {
                            if (val2 == 0) { x[rd] = val1; }
                            else { x[rd] = Integer.remainderUnsigned(val1, val2); }
                        } else { handleException(2, pc - lastInstructionSize); }
                        break;
                }
                break;
            }
            case 0b0010011: { // I-type ALU
                int imm_i = inst >> 20;
                int val1 = x[rs1];
                switch (func3) {
                    case 0b000: x[rd] = val1 + imm_i; break;
                    case 0b001: x[rd] = val1 << (imm_i & 0x1F); break;
                    case 0b010: x[rd] = (val1 < imm_i) ? 1 : 0; break;
                    case 0b011: x[rd] = (Integer.compareUnsigned(val1, imm_i) < 0) ? 1 : 0; break;
                    case 0b100: x[rd] = val1 ^ imm_i; break;
                    case 0b101:
                        if ((imm_i & 0xFE0) == 0) { x[rd] = val1 >>> (imm_i & 0x1F); }
                        else if ((imm_i & 0xFE0) == 0x400) { x[rd] = val1 >> (imm_i & 0x1F); }
                        break;
                    case 0b110: x[rd] = val1 | imm_i; break;
                    case 0b111: x[rd] = val1 & imm_i; break;
                }
                break;
            }
            case 0b0000011: { // LOAD
                int imm_i = inst >> 20;
                int rawAddr = x[rs1] + imm_i;
                try {
                    switch (func3) {
                        case 0b000: x[rd] = memory.readByte(rawAddr); break;
                        case 0b001: x[rd] = memory.readHalfWord(rawAddr); break;
                        case 0b010: x[rd] = memory.readWord(rawAddr); break;
                        case 0b100: x[rd] = memory.readByte(rawAddr) & 0xFF; break;
                        case 0b101: x[rd] = memory.readHalfWord(rawAddr) & 0xFFFF; break;
                    }
                } catch (MemoryAccessException e) {
                    handleException(5, rawAddr);
                }
                break;
            }
            case 0b0100011: { // STORE
                int imm_s = (((inst >> 25) << 5) | ((inst >> 7) & 0x1F));
                imm_s = (imm_s << 20) >> 20;
                int rawAddr = x[rs1] + imm_s;
                int val2 = x[rs2];
                try {
                    switch (func3) {
                        case 0b000: memory.writeByte(rawAddr, (byte) val2); break;
                        case 0b001: memory.writeHalfWord(rawAddr, (short) val2); break;
                        case 0b010: memory.writeWord(rawAddr, val2); break;
                    }
                } catch (MemoryAccessException e) {
                    handleException(7, rawAddr);
                }
                break;
            }
            case 0b1100011: { // BRANCH
                int imm_b = (((inst >> 31) << 12) | ((inst >> 7) & 0x1) << 11 | ((inst >> 25) & 0x3F) << 5 | ((inst >> 8) & 0xF) << 1);
                imm_b = (imm_b << 19) >> 19;
                int val1 = x[rs1];
                int val2 = x[rs2];
                boolean takeBranch = false;
                switch (func3) {
                    case 0b000: takeBranch = (val1 == val2); break;
                    case 0b001: takeBranch = (val1 != val2); break;
                    case 0b100: takeBranch = (val1 < val2); break;
                    case 0b101: takeBranch = (val1 >= val2); break;
                    case 0b110: takeBranch = (Integer.compareUnsigned(val1, val2) < 0); break;
                    case 0b111: takeBranch = (Integer.compareUnsigned(val1, val2) >= 0); break;
                }
                if (takeBranch) {
                    pc += imm_b - lastInstructionSize;
                }
                break;
            }
            case 0b0110111: { // LUI
                x[rd] = inst & 0xFFFFF000;
                break;
            }
            case 0b0010111: { // AUIPC
                x[rd] = (pc - lastInstructionSize) + (inst & 0xFFFFF000);
                break;
            }
            case 0b1101111: { // JAL
                int imm_j = (((inst >> 31) << 20) | ((inst >> 12) & 0xFF) << 12 | ((inst >> 20) & 0x1) << 11 | ((inst >> 21) & 0x3FF) << 1);
                imm_j = (imm_j << 11) >> 11;
                if (rd != 0) { x[rd] = pc; }
                pc += imm_j - lastInstructionSize;
                break;
            }
            case 0b1100111: { // JALR
                int imm_i = inst >> 20;
                int val1 = x[rs1];
                int temp = pc;
                pc = (val1 + imm_i) & ~1;
                if (rd != 0) { x[rd] = temp; }
                break;
            }
            default: {
                InstructionDecoded dec = decode(inst);
                this.lastDecodedInstruction = dec;
                execute(dec);
                return;
            }
        }
        x[0] = 0;
    }

    private void execute(InstructionDecoded instruction) {
        // Reset/Init Latches for this cycle
        this.regWrite = false;
        this.memWrite = false;
        this.aluSrcBSel = false; // Default to Reg
        this.lastRs1Val = x[instruction.getRs1()];
        this.lastRs2Val = x[instruction.getRs2()];
        this.lastImmVal = 0;

        int opcode = instruction.getOpcode();
        int rd = instruction.getRd();
        int rs1 = instruction.getRs1();
        int rs2 = instruction.getRs2();
        int func3 = instruction.getFunc3();
        int func7 = instruction.getFunc7();
        int imm_i = instruction.getImm_i();
        int imm_s = instruction.getImm_s();
        int imm_b = instruction.getImm_b();
        int imm_u = instruction.getImm_u();
        int imm_j = instruction.getImm_j();
        switch (opcode) {
            // R-type instructions
            case 0b0110011: // R-type
                switch (func3) {
                    case 0b000: // ADD/SUB/MUL
                        if (func7 == 0) {
                            lastAluResult = lastRs1Val + lastRs2Val; // ADD
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0100000) {
                            lastAluResult = lastRs1Val - lastRs2Val; // SUB
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0000001) {
                            lastAluResult = lastRs1Val * lastRs2Val; // MUL (M-extension)
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else {
                            // Illegal instruction
                            handleException(2, pc - lastInstructionSize);
                        }
                        break;
                    case 0b001: // SLL/MULH
                        if (func7 == 0) {
                            x[rd] = x[rs1] << (x[rs2] & 0x1F); // SLL
                        } else if (func7 == 0b0000001) {
                            // MULH (M-extension) - high bits of signed×signed product
                            long a = x[rs1];
                            long b = x[rs2];
                            // Sign extend to 64 bits
                            if ((a & 0x80000000L) != 0)
                                a |= 0xFFFFFFFF00000000L;
                            if ((b & 0x80000000L) != 0)
                                b |= 0xFFFFFFFF00000000L;
                            long result = a * b;
                            x[rd] = (int) (result >> 32); // High 32 bits
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b010: // SLT/MULHSU
                        if (func7 == 0) {
                            lastAluResult = (lastRs1Val < lastRs2Val) ? 1 : 0; // SLT
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0000001) {
                            // MULHSU (M-extension) - high bits of signed×unsigned product
                            long a = lastRs1Val;
                            long b = Integer.toUnsignedLong(lastRs2Val);
                            // Sign extend a to 64 bits
                            if ((a & 0x80000000L) != 0)
                                a |= 0xFFFFFFFF00000000L;
                            long result = a * b;
                            lastAluResult = (int) (result >> 32); // High 32 bits
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b011: // SLTU/MULHU
                        if (func7 == 0) {
                            x[rd] = (Integer.compareUnsigned(x[rs1], x[rs2]) < 0) ? 1 : 0; // SLTU
                        } else if (func7 == 0b0000001) {
                            // MULHU (M-extension) - high bits of unsigned×unsigned product
                            long a = Integer.toUnsignedLong(x[rs1]);
                            long b = Integer.toUnsignedLong(x[rs2]);
                            long result = a * b;
                            x[rd] = (int) (result >> 32); // High 32 bits
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b100: // XOR/DIV
                        if (func7 == 0) {
                            lastAluResult = lastRs1Val ^ lastRs2Val; // XOR
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0000001) {
                            // DIV (M-extension) - signed division
                            if (x[rs2] == 0) {
                                // Division by zero
                                x[rd] = -1; // All 1s (0xFFFFFFFF)
                            } else if (x[rs1] == Integer.MIN_VALUE && x[rs2] == -1) {
                                // Signed overflow case
                                x[rd] = Integer.MIN_VALUE;
                            } else {
                                x[rd] = x[rs1] / x[rs2];
                            }
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b101: // SRL/SRA/DIVU
                        if (func7 == 0) {
                            x[rd] = x[rs1] >>> (x[rs2] & 0x1F); // SRL
                        } else if (func7 == 0b0100000) {
                            x[rd] = x[rs1] >> (x[rs2] & 0x1F); // SRA
                        } else if (func7 == 0b0000001) {
                            // DIVU (M-extension) - unsigned division
                            if (x[rs2] == 0) {
                                // Division by zero
                                x[rd] = -1; // All 1s (0xFFFFFFFF)
                            } else {
                                x[rd] = Integer.divideUnsigned(x[rs1], x[rs2]);
                            }
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b110: // OR/REM
                        if (func7 == 0) {
                            lastAluResult = lastRs1Val | lastRs2Val; // OR
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0000001) {
                            // REM (M-extension) - signed remainder
                            if (x[rs2] == 0) {
                                // Division by zero
                                x[rd] = x[rs1]; // Return dividend
                            } else if (x[rs1] == Integer.MIN_VALUE && x[rs2] == -1) {
                                // Signed overflow case
                                x[rd] = 0;
                            } else {
                                x[rd] = x[rs1] % x[rs2];
                            }
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                    case 0b111: // AND/REMU
                        if (func7 == 0) {
                            lastAluResult = lastRs1Val & lastRs2Val; // AND
                            x[rd] = lastAluResult;
                            regWrite = true;
                        } else if (func7 == 0b0000001) {
                            // REMU (M-extension) - unsigned remainder
                            if (x[rs2] == 0) {
                                // Division by zero
                                x[rd] = x[rs1]; // Return dividend
                            } else {
                                x[rd] = Integer.remainderUnsigned(x[rs1], x[rs2]);
                            }
                        } else {
                            // Illegal instruction
                            handleException(2, pc - INSTRUCTION_SIZE);
                        }
                        break;
                }
                break;

            // I-type instructions
            case 0b0010011: // I-type ALU
                aluSrcBSel = true;
                lastImmVal = imm_i;
                regWrite = true;
                switch (func3) {
                    case 0b000: // ADDI
                        lastAluResult = lastRs1Val + imm_i;
                        x[rd] = lastAluResult;
                        break;
                    case 0b001: // SLLI
                        lastAluResult = lastRs1Val << (imm_i & 0x1F);
                        x[rd] = lastAluResult;
                        break;
                    case 0b010: // SLTI
                        lastAluResult = (lastRs1Val < imm_i) ? 1 : 0;
                        x[rd] = lastAluResult;
                        break;
                    case 0b011: // SLTIU
                        lastAluResult = (Integer.compareUnsigned(lastRs1Val, imm_i) < 0) ? 1 : 0;
                        x[rd] = lastAluResult;
                        break;
                    case 0b100: // XORI
                        lastAluResult = lastRs1Val ^ imm_i;
                        x[rd] = lastAluResult;
                        break;
                    case 0b101: // SRLI/SRAI
                        if ((imm_i & 0xFE0) == 0) {
                            lastAluResult = lastRs1Val >>> (imm_i & 0x1F); // SRLI
                            x[rd] = lastAluResult;
                        } else if ((imm_i & 0xFE0) == 0x400) {
                            lastAluResult = lastRs1Val >> (imm_i & 0x1F); // SRAI
                            x[rd] = lastAluResult;
                        }
                        break;
                    case 0b110: // ORI
                        lastAluResult = lastRs1Val | imm_i;
                        x[rd] = lastAluResult;
                        break;
                    case 0b111: // ANDI
                        lastAluResult = lastRs1Val & imm_i;
                        x[rd] = lastAluResult;
                        break;
                }
                break;

            // Load instructions
            case 0b0000011: // LOAD
                aluSrcBSel = true;
                lastImmVal = imm_i;
                regWrite = true;
                try {
                    // ALU Result for Load is the Address
                    lastAluResult = lastRs1Val + imm_i;
                    int address = mapAddress(lastAluResult);

                    switch (func3) {
                        case 0b000: // LB
                            lastMemReadVal = memory.readByte(address);
                            x[rd] = lastMemReadVal;
                            break;
                        case 0b001: // LH
                            lastMemReadVal = memory.readHalfWord(address);
                            x[rd] = lastMemReadVal;
                            break;
                        case 0b010: // LW
                            lastMemReadVal = memory.readWord(address);
                            x[rd] = lastMemReadVal;
                            break;
                        case 0b100: // LBU
                            lastMemReadVal = memory.readByte(address) & 0xFF; // Logic separate from latch if strictly
                                                                              // raw?
                            // But usually we latch what we write back or coming from memory bus.
                            // Let's latch the raw read? Or the sign-extended result?
                            // Ripes shows values on wires. Output of data mem usually raw.
                            // But since x[rd] gets the extended value, let's latch that for simplicity of
                            // "Result"
                            x[rd] = lastMemReadVal;
                            break;
                        case 0b101: // LHU
                            lastMemReadVal = memory.readHalfWord(address) & 0xFFFF;
                            x[rd] = lastMemReadVal;
                            break;
                    }
                } catch (MemoryAccessException e) {
                    // Handle load access fault
                    handleException(5, lastRs1Val + imm_i); // 5 = load access fault
                }
                break;

            // Store instructions
            case 0b0100011: // STORE
                aluSrcBSel = true;
                lastImmVal = imm_s;
                memWrite = true;
                lastMemWriteVal = lastRs2Val; // Store uses rs2 as data source
                try {
                    lastAluResult = lastRs1Val + imm_s;
                    int address = mapAddressForWrite(lastAluResult);
                    switch (func3) {
                        case 0b000: // SB
                            memory.writeByte(address, (byte) lastRs2Val);
                            break;
                        case 0b001: // SH
                            memory.writeHalfWord(address, (short) lastRs2Val);
                            break;
                        case 0b010: // SW
                            memory.writeWord(address, lastRs2Val);
                            break;
                    }
                } catch (MemoryAccessException e) {
                    // Handle store access fault
                    handleException(7, lastRs1Val + imm_s); // 7 = store/AMO access fault
                }
                break;

            // Branch instructions
            case 0b1100011: // BRANCH
                boolean takeBranch = false;
                // ALU performs comparison (Subtraction)
                lastAluResult = lastRs1Val - lastRs2Val;

                switch (func3) {
                    case 0b000: // BEQ
                        takeBranch = (lastRs1Val == lastRs2Val);
                        break;
                    case 0b001: // BNE
                        takeBranch = (lastRs1Val != lastRs2Val);
                        break;
                    case 0b100: // BLT
                        takeBranch = (lastRs1Val < lastRs2Val);
                        break;
                    case 0b101: // BGE
                        takeBranch = (lastRs1Val >= lastRs2Val);
                        break;
                    case 0b110: // BLTU
                        takeBranch = (Integer.compareUnsigned(lastRs1Val, lastRs2Val) < 0);
                        break;
                    case 0b111: // BGEU
                        takeBranch = (Integer.compareUnsigned(lastRs1Val, lastRs2Val) >= 0);
                        break;
                }
                if (takeBranch) {
                    pc += imm_b - lastInstructionSize;
                }
                break;

            // Jump instructions
            case 0b1101111: // JAL
                // PC+4 is written to rd
                if (rd != 0) {
                    x[rd] = pc;
                    regWrite = true;
                }

                pc += imm_j - lastInstructionSize;
                break;

            case 0b1100111: // JALR
                aluSrcBSel = true;
                lastImmVal = imm_i;
                lastAluResult = lastRs1Val + imm_i; // Target Address calculation

                int temp = pc;
                pc = lastAluResult & ~1;

                if (rd != 0) {
                    x[rd] = temp;
                    regWrite = true;
                }
                break;

            // LUI and AUIPC
            case 0b0110111: // LUI
                aluSrcBSel = true;
                lastImmVal = imm_u;
                lastAluResult = imm_u;
                x[rd] = lastAluResult;
                regWrite = true;
                break;

            case 0b0010111: // AUIPC
                aluSrcBSel = true;
                lastImmVal = imm_u;
                lastAluResult = pc - lastInstructionSize + imm_u;
                x[rd] = lastAluResult;
                regWrite = true;
                break;

            case 0b1110011: // SYSTEM
                if (func3 == 0) {
                    if (imm_i == 0) { // ECALL
                        // Mark that an ECALL occurred - let the kernel handle it
                        lastInstructionWasEcall = true;
                        // Don't handle the system call here - let the kernel's SystemCallHandler do it
                        // The kernel will check isEcall() and call the appropriate handler
                    } else if (imm_i == 1) { // EBREAK
                        handleQemuSemihosting();
                    } else if (imm_i == 0x302) { // MRET
                        // Return from M-mode trap
                        if (privilegeMode != PRIVILEGE_MACHINE) {
                            // Illegal instruction exception if executed in lower privilege mode
                            handleException(2, pc - lastInstructionSize);
                        } else {
                            returnFromException(PRIVILEGE_MACHINE);
                        }
                    } else if (imm_i == 0x102) { // SRET
                        // Return from S-mode trap
                        if (privilegeMode < PRIVILEGE_SUPERVISOR) {
                            // Illegal instruction exception if executed in U-mode
                            handleException(2, pc - lastInstructionSize);
                        } else {
                            returnFromException(PRIVILEGE_SUPERVISOR);
                        }
                    }
                } else {
                    // CSR instructions
                    int csrAddr = imm_i & 0xFFF;
                    int oldCsrValue = readCSR(csrAddr);
                    int newValue;

                    switch (func3) {
                        case 0b001: // CSRRW
                            newValue = x[rs1];
                            break;
                        case 0b010: // CSRRS
                            newValue = oldCsrValue | x[rs1];
                            break;
                        case 0b011: // CSRRC
                            newValue = oldCsrValue & ~x[rs1];
                            break;
                        case 0b101: // CSRRWI
                            newValue = rs1; // Immediate value is in rs1 field
                            break;
                        case 0b110: // CSRRSI
                            newValue = oldCsrValue | rs1; // Immediate value is in rs1 field
                            break;
                        case 0b111: // CSRRCI
                            newValue = oldCsrValue & ~rs1; // Immediate value is in rs1 field
                            break;
                        default:
                            newValue = oldCsrValue; // No change for unknown func3
                            break;
                    }

                    // Update the CSR register directly
                    csrRegisters.put(csrAddr, newValue);

                    // Handle side effects if needed
                    if (csrAddr == MSTATUS || csrAddr == SSTATUS) {
                        handleCSRSideEffects(csrAddr, newValue, oldCsrValue);
                    }

                    if (rd != 0) {
                        x[rd] = oldCsrValue;
                    }
                }
                break;
            case 0x2F: // Atomic Operations (RV32A)
                executeAtomic(instruction);
                break;
        }

        // Hardwired zero register x[0] must always be 0
        x[0] = 0;
    }

    public void turnOff() {
        this.running = false;
        if (this.inputThread != null) {
            this.inputThread.interrupt();
        }
    }

    private void handleQemuSemihosting() {
        if (x[17] == 93) { // Exit operation
            this.running = false;
            System.out.println("Program exited with code: " + x[10]);
        }
    }

    private void executeAtomic(InstructionDecoded instr) {
        executeAtomic(instr, x[instr.getRs1()], x[instr.getRs2()]);
    }

    private void executeAtomic(InstructionDecoded instr, int opA, int opB) {
        int funct5 = (instr.getFunc7() >> 2);
        int aq = (instr.getFunc7() >> 1) & 1; // Acquire bit (ordering)
        int rl = instr.getFunc7() & 1; // Release bit (ordering)
        int rs1 = instr.getRs1();
        int rs2 = instr.getRs2();
        int rd = instr.getRd();
        int func3 = instr.getFunc3(); // Width (2 = word)

        if (func3 != 2) {
            handleException(2, pc - lastInstructionSize); // Illegal instruction if not 32-bit
            return;
        }

        try {
            int virtualAddr = opA;
            // Use mapAddressForWrite to ensure translation and permissions check
            int physAddr = mapAddressForWrite(virtualAddr);

            // CRITICAL: We lock the memory object to ensure atomicity at the Java level
            synchronized (memory) {
                int loadedValue = memory.readWord(physAddr); // 1. Load
                int result = 0;

                // 2. Operation
                switch (funct5) {
                    case 0x01: // AMOSWAP
                        result = opB;
                        break;
                    case 0x00: // AMOADD
                        result = loadedValue + opB;
                        break;
                    case 0x04: // AMOXOR
                        result = loadedValue ^ opB;
                        break;
                    case 0x0C: // AMOAND
                        result = loadedValue & opB;
                        break;
                    case 0x08: // AMOOR
                        result = loadedValue | opB;
                        break;
                    case 0x10: // AMOMIN
                        result = Math.min(loadedValue, opB);
                        break;
                    case 0x14: // AMOMAX
                        result = Math.max(loadedValue, opB);
                        break;
                    case 0x18: // AMOMINU
                        result = (Integer.compareUnsigned(loadedValue, opB) < 0) ? loadedValue : opB;
                        break;
                    case 0x1C: // AMOMAXU
                        result = (Integer.compareUnsigned(loadedValue, opB) > 0) ? loadedValue : opB;
                        break;
                    case 0x02: // LR.W (Load Reserved)
                        // Register this reservation in MemoryManager (see Step 2b below)
                        memory.registerReservation(physAddr, this.cpuId);
                        result = loadedValue;
                        // LR does NOT write back to memory, it just loads
                        if (rd != 0) x[rd] = result;
                        return;
                    case 0x03: // SC.W (Store Conditional)
                        // Check if reservation is still valid
                        if (memory.checkReservation(physAddr, this.cpuId)) {
                            memory.writeWord(physAddr, opB);
                            if (rd != 0) x[rd] = 0; // Success (0)
                        } else {
                            if (rd != 0) x[rd] = 1; // Failure (nonzero)
                        }
                        return;
                    default:
                        // Illegal instruction exception
                        handleException(2, pc - lastInstructionSize);
                        return;
                }

                // 3. Store Back (for AMOs only, not LR/SC)
                memory.writeWord(physAddr, result);
                if (rd != 0) {
                    x[rd] = loadedValue; // AMOs write the ORIGINAL value to rd
                }
            }
        } catch (MemoryAccessException e) {
            handleException(7, opA); // Store/AMO Access Fault
        } finally {
            x[0] = 0;
        }
    }

    private void displayRegisters() {
        String[] regNames = {
                "zero", "ra", "sp", "gp", "tp", "t0", "t1", "t2",
                "s0/fp", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
                "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7",
                "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6"
        };

        System.out.println("\nRegister Values:");
        System.out.println("PC: 0x" + String.format("%08X", pc));

        for (int i = 0; i < x.length; i++) {
            if (x[i] != 0) { // Only show non-zero registers to reduce clutter
                System.out.printf("x%d (%s): 0x%08X\n", i, regNames[i], x[i]);
            }
        }
        System.out.println("------------------------");
    }

    /**
     * Maps a virtual address to a physical address and validates access permissions
     * 
     * @param virtualAddr The virtual address to map
     * @return The physical address
     */
    private int mapAddress(int virtualAddr) {
        // Handle MMIO addresses (UART & Framebuffer) - pass through unchanged
        if (checkMMIOAddress(virtualAddr)) {
            return virtualAddr;
        }

        // Check if virtual memory translation is enabled in S-mode
        if (privilegeMode <= PRIVILEGE_SUPERVISOR && (readCSR(SATP) & 0x80000000) != 0) {
            // In a real implementation, we would perform page table walks here
            // For now, we'll implement a simple identity mapping with permission checks
            try {
                memory.validateAccess(virtualAddr, privilegeMode);
            } catch (MemoryAccessException e) {
                // Convert to runtime exception for now
                throw new RuntimeException("Memory access violation: " + e.getMessage());
            }
            return virtualAddr;
        }

        // For ELF-loaded programs, use virtual addresses directly
        // The SimpleMemory class will handle the translation to physical addresses
        return virtualAddr;
    }

    /**
     * Maps a virtual address to a physical address for write access and validates
     * permissions
     * 
     * @param virtualAddr The virtual address to map
     * @return The physical address
     */
    private int mapAddressForWrite(int virtualAddr) {
        int physicalAddr = mapAddress(virtualAddr);
        // Additional write permission check could be added here
        return physicalAddr;
    }

    // Test-purpose only methods
    public void setRegister(int index, int value) {
        if (index >= 0 && index < x.length) {
            x[index] = value;
        }
    }

    public int getRegister(int index) {
        if (index >= 0 && index < x.length) {
            return x[index];
        }
        return 0;
    }

    /**
     * Get the current privilege mode (for testing)
     * 
     * @return The current privilege mode
     */
    public int getPrivilegeMode() {
        return privilegeMode;
    }

    /**
     * Set the program counter (for testing)
     * 
     * @param value The new PC value
     */
    public void setPc(int value) {
        pc = value;
    }

    /**
     * Write to a CSR register (for testing)
     * 
     * @param csrAddr The CSR address
     * @param value   The value to write
     */
    public void writeCSRTest(int csrAddr, int value) {
        csrRegisters.put(csrAddr, value);
    }

    /**
     * Read from a CSR register (for testing)
     * 
     * @param csrAddr The CSR address
     * @return The value of the CSR register
     */
    public int readCSRTest(int csrAddr) {
        return csrRegisters.getOrDefault(csrAddr, 0);
    }

    // setId moved to top to handle initialization logic

    public int getId() {
        return cpuId;
    }

    /**
     * Gets the current program counter value.
     * 
     * @return The current program counter
     */
    /*
     * public int getProgramCounter() {
     * return pc;
     * }
     */

    /**
     * Sets the program counter to a specific value.
     * 
     * @param pc The new program counter value
     */
    /*
     * public void setProgramCounter(int pc) {
     * this.pc = pc;
     * }
     */

    /**
     * Gets the current register values.
     * 
     * @return The current register values
     */
    /*
     * public int[] getRegisters() {
     * return x;
     * }
     */

    /**
     * Sets the register values.
     * 
     * @param registers The new register values
     */
    /*
     * public void setRegisters(int[] registers) {
     * if (registers.length == 32) {
     * System.arraycopy(registers, 0, this.x, 0, 32);
     * }
     * }
     */

    public void executeTest(InstructionDecoded inst) {
        execute(inst);
    }

    /**
     * Test method to execute a raw instruction
     * 
     * @param instruction The raw 32-bit instruction to execute
     */
    public void testExecuteInstruction(int instruction) {
        InstructionDecoded decoded = decode(instruction);
        execute(decoded);
    }

    public int mapAddressTest(int i) {
        return mapAddress(i);
    }

    public void find13And12(byte[] arr) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == 13 || arr[i] == 12) {
                if (arr[i] == 13) {
                    System.out.println("Found 13 at index " + i);
                } else {
                    System.out.println("Found 12 at index " + i);
                }
            }
        }
    }

    public boolean checkMMIOAddress(int virtualAddr) {
        return MemoryManager.isMmioAddress(virtualAddr);
    }

    public boolean checkUARTAddress(int virtualAddr) {
        return checkMMIOAddress(virtualAddr);
    }

    // Task management is now handled by the kernel, not the CPU
    // These methods have been removed to maintain proper separation of concerns
}
