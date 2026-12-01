package cse311.gui.components;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HexMemoryViewPresetsTest {

    @Test
    void testDynamicPresetsStayWithinConfiguredRamBounds() {
        int eightMb = 8 * 1024 * 1024;
        Map<String, Long> presets8Mb = HexMemoryView.buildDynamicPresets(eightMb);

        int smallRam = 64 * 1024;
        Map<String, Long> presets64Kb = HexMemoryView.buildDynamicPresets(smallRam);

        assertAll("dynamicPresetsBounds",
            () -> assertFalse(presets8Mb.isEmpty(), "8MB presets should not be empty"),
            () -> assertTrue(presets8Mb.values().stream()
                    .filter(addr -> addr >= 0L)
                    .allMatch(addr -> addr < eightMb && (addr & 0xFL) == 0L),
                    "All 8MB preset addresses must be 16-byte aligned and strictly within 8MB RAM"),
            () -> assertTrue(presets8Mb.values().contains(0x007FF000L),
                    "8MB presets should include Top of RAM at 0x007FF000"),
            () -> assertTrue(presets64Kb.values().stream()
                    .filter(addr -> addr >= 0L)
                    .allMatch(addr -> addr < smallRam && (addr & 0xFL) == 0L),
                    "All 64KB preset addresses must stay strictly within 64KB RAM")
        );
    }
}
