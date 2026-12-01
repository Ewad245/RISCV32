package cse311.gui.components;

import cse311.MemoryManager;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Separator;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class HexMemoryView extends VBox {

    private static final int ROW_SIZE = 16;
    private static final int CODE_REGION_ADDR = 0x10000;
    private static final int HEAP_REGION_ADDR = 0x100000;
    private static final long FIRST_NON_ZERO_SENTINEL = -1L;
    private static final String PRESET_PLACEHOLDER = "Presets...";
    private static final String PRESET_FIRST_NON_ZERO = "First Non-Zero Row";

    private final MemoryManager memory;
    private final ListView<Integer> listView;
    private final List<Integer> allAddresses;
    private final ObservableList<Integer> displayedItems;
    private final ExecutorService snapshotExecutor;
    private final AtomicBoolean updateInProgress = new AtomicBoolean(false);
    private final AtomicBoolean isShutdown = new AtomicBoolean(false);

    // Double-buffered snapshots: FX thread reads frontSnapshot, worker fills backSnapshot.
    // Swapped strictly on the FX thread while updateInProgress == true.
    private byte[] frontSnapshot;
    private byte[] backSnapshot;
    private List<Integer> nonZeroAddresses;
    private volatile boolean hideZeroRows;

    // Pre-computed hex lookup table for performance
    private static final String[] HEX_LOOKUP = new String[256];
    static {
        for (int i = 0; i < 256; i++) {
            HEX_LOOKUP[i] = String.format("%02X ", i);
        }
    }

    public HexMemoryView(MemoryManager memory) {
        this.memory = memory;
        this.setPadding(new Insets(10));
        this.setSpacing(10);

        this.snapshotExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "HexMemoryView-Snapshot");
            t.setDaemon(true);
            return t;
        });

        // Pre-allocate reusable double buffers for zero-allocation refreshes
        byte[] memData = memory.getByteMemory();
        int memSize = memData.length;
        this.frontSnapshot = memData.clone();
        this.backSnapshot = new byte[memSize];

        // Toolbar with filter option
        CheckBox hideZeroCheckBox = new CheckBox("Hide Zero Rows");
        hideZeroCheckBox.setSelected(false);
        hideZeroCheckBox.setOnAction(e -> {
            hideZeroRows = hideZeroCheckBox.isSelected();
            if (hideZeroRows) {
                nonZeroAddresses = computeNonZeroAddresses(frontSnapshot);
            }
            applyFilter();
        });

        // Jump to address controls
        Label lblJump = new Label("Jump:");
        TextField txtJump = new TextField();
        txtJump.setPromptText("Hex (e.g. 10000)");
        txtJump.setPrefWidth(120);

        Button btnJump = new Button("Go");
        Label lblJumpStatus = new Label();
        lblJumpStatus.setStyle("-fx-text-fill: #e74c3c; -fx-font-size: 11px;");

        Map<String, Long> presetAddresses = buildDynamicPresets(memSize);
        ComboBox<String> presetCombo = new ComboBox<>();
        presetCombo.getItems().add(PRESET_PLACEHOLDER);
        presetCombo.getItems().addAll(presetAddresses.keySet());
        presetCombo.setValue(PRESET_PLACEHOLDER);
        presetCombo.setOnAction(e -> {
            String val = presetCombo.getValue();
            if (val == null || PRESET_PLACEHOLDER.equals(val)) {
                return;
            }
            Long presetAddr = presetAddresses.get(val);
            if (presetAddr == null) {
                return;
            }
            long addr = (presetAddr == FIRST_NON_ZERO_SENTINEL)
                    ? findFirstNonZeroRow(frontSnapshot)
                    : presetAddr;
            if (addr < 0) {
                lblJumpStatus.setText("All RAM rows are currently zero");
                return;
            }
            txtJump.setText(String.format("0x%08X", addr));
            jumpToAddress(addr, lblJumpStatus, memSize);
        });

        Runnable doJump = () -> {
            String text = txtJump.getText();
            if (text == null || text.trim().isEmpty()) {
                return;
            }
            try {
                long addr = Long.parseUnsignedLong(text.trim().replaceAll("(?i)^0x", ""), 16);
                jumpToAddress(addr, lblJumpStatus, memSize);
            } catch (NumberFormatException ex) {
                lblJumpStatus.setText("Invalid hex");
            }
        };

        btnJump.setOnAction(e -> doJump.run());
        txtJump.setOnAction(e -> doJump.run());

        HBox toolbar = new HBox(10, hideZeroCheckBox, new Separator(Orientation.VERTICAL),
                lblJump, txtJump, btnJump, presetCombo, lblJumpStatus);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(0, 0, 5, 0));

        Label header = new Label("Address      00 01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F   ASCII");
        header.setFont(Font.font("Monospaced", 14));

        listView = new ListView<>();
        listView.setStyle("-fx-font-family: 'Monospaced'; -fx-font-size: 14;");
        VBox.setVgrow(listView, Priority.ALWAYS);

        int numRows = (memSize + ROW_SIZE - 1) / ROW_SIZE;
        allAddresses = new ArrayList<>(numRows);
        for (int i = 0; i < memSize; i += ROW_SIZE) {
            allAddresses.add(i);
        }

        nonZeroAddresses = Collections.emptyList();
        displayedItems = FXCollections.observableArrayList(allAddresses);
        listView.setItems(displayedItems);

        // Use a cell factory to render the row content on demand (Virtualization)
        listView.setCellFactory(param -> new HexRowCell());

        this.getChildren().addAll(toolbar, header, listView);
    }

    static Map<String, Long> buildDynamicPresets(int memSize) {
        Map<String, Long> presets = new LinkedHashMap<>();
        presets.put("RAM Base (0x00000000)", 0x0L);
        if (memSize > CODE_REGION_ADDR) {
            presets.put("Low RAM / Code (0x00010000)", (long) CODE_REGION_ADDR);
        }
        if (memSize > HEAP_REGION_ADDR) {
            presets.put("Heap Region (0x00100000)", (long) HEAP_REGION_ADDR);
        }
        if (memSize > ROW_SIZE) {
            long midRam = (memSize / 2L) & ~0xFL;
            presets.put(String.format("Mid RAM (0x%08X)", midRam), midRam);
            long topRam = Math.max(0L, (memSize - 0x1000L) & ~0xFL);
            if (topRam != midRam && topRam > 0L) {
                presets.put(String.format("Top of RAM (0x%08X)", topRam), topRam);
            }
        }
        presets.put(PRESET_FIRST_NON_ZERO, FIRST_NON_ZERO_SENTINEL);
        return presets;
    }

    private static long findFirstNonZeroRow(byte[] mem) {
        for (int addr = 0; addr < mem.length; addr += ROW_SIZE) {
            if (!isRowAllZeros(addr, mem)) {
                return addr;
            }
        }
        return -1L;
    }

    public void update() {
        if (isShutdown.get() || !updateInProgress.compareAndSet(false, true)) {
            return;
        }

        final boolean computeNonZero = hideZeroRows;
        final byte[] targetBackBuffer = backSnapshot;

        snapshotExecutor.execute(() -> {
            try {
                byte[] src = memory.getByteMemory();
                int copyLen = Math.min(src.length, targetBackBuffer.length);
                System.arraycopy(src, 0, targetBackBuffer, 0, copyLen);

                List<Integer> computedNonZero = computeNonZero
                        ? computeNonZeroAddresses(targetBackBuffer)
                        : null;

                Platform.runLater(() -> {
                    try {
                        if (isShutdown.get()) {
                            return;
                        }
                        // Swap front and back buffers cleanly on FX thread
                        byte[] previousFront = frontSnapshot;
                        frontSnapshot = targetBackBuffer;
                        backSnapshot = previousFront;

                        if (hideZeroRows) {
                            nonZeroAddresses = (computedNonZero != null)
                                    ? computedNonZero
                                    : computeNonZeroAddresses(frontSnapshot);
                            if (!displayedItems.equals(nonZeroAddresses)) {
                                displayedItems.setAll(nonZeroAddresses);
                            } else {
                                listView.refresh();
                            }
                        } else {
                            // Only re-render visible cells instead of replacing 524k items
                            listView.refresh();
                        }
                    } finally {
                        updateInProgress.set(false);
                    }
                });
            } catch (IllegalStateException e) {
                // FX toolkit shutting down
                updateInProgress.set(false);
            }
        });
    }

    public void shutdown() {
        if (isShutdown.compareAndSet(false, true)) {
            snapshotExecutor.shutdownNow();
        }
    }

    private List<Integer> computeNonZeroAddresses(byte[] mem) {
        List<Integer> nonZero = new ArrayList<>();
        int memSize = mem.length;

        for (int addr = 0; addr < memSize; addr += ROW_SIZE) {
            if (!isRowAllZeros(addr, mem)) {
                nonZero.add(addr);
            }
        }
        return nonZero;
    }

    private void applyFilter() {
        List<Integer> newItems = hideZeroRows ? nonZeroAddresses : allAddresses;
        displayedItems.setAll(newItems);
    }

    private static boolean isRowAllZeros(int address, byte[] mem) {
        int end = Math.min(address + ROW_SIZE, mem.length);
        for (int i = address; i < end; i++) {
            if (mem[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private class HexRowCell extends ListCell<Integer> {
        @Override
        protected void updateItem(Integer address, boolean empty) {
            super.updateItem(address, empty);
            if (empty || address == null) {
                setText(null);
            } else {
                setText(formatRow(address));
            }
        }
    }

    private String formatRow(int address) {
        StringBuilder sb = new StringBuilder(80);
        // Address: 8 chars hex
        sb.append(String.format("%08X:    ", address));

        byte[] mem = frontSnapshot;
        StringBuilder ascii = new StringBuilder(ROW_SIZE);

        for (int i = 0; i < ROW_SIZE; i++) {
            int currentAddr = address + i;
            if (currentAddr < mem.length) {
                int b = mem[currentAddr] & 0xFF; // Unsigned byte
                sb.append(HEX_LOOKUP[b]);

                // Printable ASCII range
                char c = (b >= 32 && b <= 126) ? (char) b : '.';
                ascii.append(c);
            } else {
                sb.append("   ");
                ascii.append(' ');
            }
        }

        sb.append("  "); // Spacer
        sb.append(ascii);

        return sb.toString();
    }

    private void jumpToAddress(long address, Label statusLabel, int memSize) {
        if (address < 0) {
            statusLabel.setText("Invalid address");
            return;
        }
        if (address >= memSize) {
            statusLabel.setText(String.format("0x%08X is MMIO/Virtual (Physical RAM: 0x0-0x%08X)", address, memSize));
            return;
        }
        statusLabel.setText("");
        int targetRow = (int) (address & ~0xFL);
        int index;
        if (hideZeroRows) {
            index = Collections.binarySearch(displayedItems, targetRow);
            if (index < 0) {
                index = Math.max(0, -(index + 1) - 1);
            }
        } else {
            index = targetRow / ROW_SIZE;
        }
        if (index >= 0 && index < displayedItems.size()) {
            listView.scrollTo(index);
            listView.getSelectionModel().select(index);
        }
    }
}
