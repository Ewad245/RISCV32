package cse311.gui;

import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import java.net.URL;
import java.util.ResourceBundle;

import cse311.kernel.Kernel;
import cse311.RV32Computer;
import cse311.RV32Cpu;
import cse311.Constants.MemoryMode;
import cse311.Logger.FileLogger;

import cse311.gui.components.AssemblyView;
import cse311.gui.components.ConsoleView;
import cse311.gui.components.CpuView;
import cse311.gui.components.PipelineView;
import cse311.gui.components.HexMemoryView;

import cse311.gui.components.MemoryView;
import cse311.gui.components.SchedulerView;
import cse311.gui.components.SidebarView;
import cse311.kernel.process.Task;
import cse311.kernel.plugin.PluginLoader;
import cse311.kernel.scheduler.Scheduler;
import cse311.kernel.contiguous.AllocationStrategy;
import cse311.kernel.contiguous.ContiguousMemoryManager;
import cse311.kernel.NonContiguous.paging.PagedMemoryManager;
import cse311.kernel.NonContiguous.paging.ReplacementPolicy;
import cse311.kernel.NonContiguous.paging.DemandPager;
import cse311.MemoryManager;
import javafx.animation.AnimationTimer;
import javafx.stage.FileChooser;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.Priority;
import javafx.application.Platform;
import cse311.gui.platform.PlatformEnvironment;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.Dialog;
import javafx.scene.control.Separator;
import javafx.scene.layout.GridPane;
import cse311.kernel.scheduler.RoundRobinScheduler;
import cse311.kernel.contiguous.FirstFitStrategy;
import cse311.kernel.NonContiguous.paging.ClockPolicy;
import cse311.kernel.NonContiguous.paging.Pager;

@SuppressWarnings({
        "PMD.AvoidDuplicateLiterals",
        "PMD.AvoidCatchingGenericException",
        "PMD.RelianceOnDefaultCharset",
        "PMD.AvoidLiteralsInIfCondition"
})
public class MainController implements Initializable {

    // Inject items from FXML using their fx:id
    @FXML
    private Button btnPause;
    @FXML
    private Button btnResume;
    @FXML
    private Button btnStep;
    @FXML
    private Slider speedSlider;
    @FXML
    private Label lblStatus;

    // Containers where we will add our dynamic Java components
    @FXML
    private VBox sidebarContainer;
    @FXML
    private TabPane cpuTabs;
    @FXML
    private VBox schedulerContainer;
    @FXML
    private Label lblSchedulerTitle;
    @FXML
    private VBox memoryContainer; // Dashboard memory view
    @FXML
    private Label lblMemoryTitle;
    @FXML
    private VBox memoryTabContainer; // Full memory tab view
    @FXML
    private VBox screenContainer; // Screen tab view

    // Datapath components

    @FXML
    private VBox consoleContainer;

    @FXML
    private StackPane viewStack;
    @FXML
    private SplitPane dashboardPane;

    private final Kernel kernel;
    @SuppressWarnings("PMD.UnusedPrivateField")
    private final RV32Computer computer;
    private final GuiApp guiApp;

    // Sub-components (Logic remains in Java)
    private CpuView[] cpuViews;
    private AssemblyView[] assemblyViews;
    private AssemblyView unifiedAssemblyView;
    private SchedulerView schedulerView;
    private MemoryView memoryView;
    private HexMemoryView hexMemoryView;
    private cse311.gui.components.ScreenView screenView;

    private SidebarView sidebarView;
    private ConsoleView consoleView;
    private AnimationTimer uiUpdateTimer;

    // Placeholders for dynamic AssemblyView switching (Option B)
    private VBox[] dashboardAssemblyContainers;
    private VBox[] datapathAssemblyContainers;

    // Dirty-tracking state to avoid redundant JavaFX layout/text updates
    private Boolean lastPausedState;
    private int[] lastTabPids;
    private boolean[] lastTracingEnabled;

    public MainController(Kernel kernel, RV32Computer computer, GuiApp guiApp) {
        this.kernel = kernel;
        this.computer = computer;
        this.guiApp = guiApp;
        // NOTE: We don't build UI here anymore!
    }

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        // This method is called automatically after FXML is loaded.
        // Initialize your custom dynamic components here.

        initializeToolbarLogic();
        initializeDashboard();
        initializeDatapath();
        initializeConsole();
        initializeSidebar();

        startUpdateLoop(); // Your existing animation timer logic
    }

    private void initializeToolbarLogic() {
        speedSlider.valueProperty().addListener((obs, oldVal, newVal) -> {
            kernel.setExecutionSpeed(newVal.intValue());
        });

        // Initial status update
        lblStatus.setText("Status: Running");
    }

    @FXML
    public void handlePause() {
        kernel.pause();
    }

    @FXML
    public void handleResume() {
        kernel.resume();
    }

    @FXML
    public void handleStepInstruction() {
        if (!kernel.isPaused()) {
            kernel.pause();
        }
        int activeCore = (cpuTabs != null && cpuTabs.getSelectionModel().getSelectedIndex() >= 0)
                ? cpuTabs.getSelectionModel().getSelectedIndex()
                : 0;
        RV32Cpu cpu = kernel.getCpu(activeCore);
        if (cpu != null) {
            try {
                cpu.step();
            } catch (Exception e) {
                FileLogger.log("Step PC error: " + e.getMessage());
            }
            updateUI();
        }
    }

    @SuppressWarnings("PMD.UnusedPrivateMethod")
    @FXML
    private void onNewSimulationClicked() {
        PlatformEnvironment.getManager().showConfirmationAlert(
            "New Simulation",
            "Start a New Simulation?",
            "This will stop the current simulation and reset all memory, registers, and loaded processes. Are you sure you want to continue?",
            btnPause.getScene().getWindow(),
            () -> {
                cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.INFO, "Starting new simulation from menu.");
                MemoryMode currentMode = (kernel.getMemory() instanceof ContiguousMemoryManager) ? 
                        MemoryMode.CONTIGUOUS : MemoryMode.PAGING;
                guiApp.restartInMode(currentMode);
            }
        );
    }

    @FXML
    public void onLoadDiskImageClicked() {
        PlatformEnvironment.getManager().chooseOpenFile(
            btnPause,
            "Select Disk Image",
            "Disk Image Files",
            "*.img",
            selectedFile -> {
                guiApp.setDiskImagePath(selectedFile.getAbsolutePath());
                PlatformEnvironment.getManager().showConfirmationAlert(
                    "Restart Required",
                    "Load Disk Image",
                    "The new disk image path has been set. The simulator must restart to mount the new image. Do you want to restart now?",
                    btnPause.getScene().getWindow(),
                    () -> {
                        MemoryMode currentMode = (kernel.getMemory() instanceof ContiguousMemoryManager) ? 
                                MemoryMode.CONTIGUOUS : MemoryMode.PAGING;
                        guiApp.restartInMode(currentMode);
                    }
                );
            }
        );
    }

    @SuppressWarnings("PMD.UnusedPrivateMethod")
    @FXML
    private void onExitClicked() {
        shutdown();
        PlatformEnvironment.getManager().exit(btnPause.getScene().getWindow());
    }

    @SuppressWarnings("PMD.UnusedPrivateMethod")
    @FXML
    private void onAboutClicked() {
        PlatformEnvironment.getManager().showInfoAlert("About", "RISC-V OS Simulator", "Designed for CSE311.\nSupports dynamic algorithm hot-swapping.", btnPause.getScene().getWindow());
    }

    @FXML
    public void onImportSchedulerClicked() {
        PlatformEnvironment.getManager().chooseOpenFile(
            btnPause, "Select Custom Scheduler JAR", "JAR Files", "*.jar", this::loadSchedulerFromFile);
    }

    private void loadSchedulerFromFile(File selectedFile) {
        try {
            Scheduler customScheduler = PluginLoader.loadCustomScheduler(selectedFile);
            customScheduler.setTimeSlice(kernel.getConfig().getTimeSlice());
            kernel.setScheduler(customScheduler);
            updateAlgorithmLabels();

            PlatformEnvironment.getManager().showInfoAlert("Success", "Scheduler Loaded", 
                "Successfully loaded and activated: " + customScheduler.getClass().getSimpleName(), 
                btnPause.getScene().getWindow());
        } catch (Exception e) {
            FileLogger.log(FileLogger.LogLevel.ERROR, "Failed to load scheduler plugin: " + e.getMessage());
            FileLogger.log(e);
            PlatformEnvironment.getManager().showErrorAlert("Error", "Failed to Load Scheduler", 
                "Error: " + e.getMessage(), btnPause.getScene().getWindow());
        }
    }

    @FXML
    private void onImportMemoryAllocatorClicked() {
        MemoryManager currentMemory = kernel.getMemory();

        if (!(currentMemory instanceof ContiguousMemoryManager)) {
            PlatformEnvironment.getManager().showConfirmationAlert("Mode Mismatch", "Switch to Contiguous Memory Mode?",
                "Allocation strategies only apply to Contiguous memory mode.\nSwitching will restart the simulator and reset all running processes.",
                btnPause.getScene().getWindow(), () -> {
                    guiApp.restartInMode(MemoryMode.CONTIGUOUS, this::onImportMemoryAllocatorClicked);
                });
            return;
        }

        PlatformEnvironment.getManager().chooseOpenFile(
            btnPause, "Select Custom Memory Allocator JAR", "JAR Files", "*.jar", this::loadAllocatorFromFile);
    }

    private void loadAllocatorFromFile(File selectedFile) {
        MemoryManager currentMemory = kernel.getMemory();
        if (!(currentMemory instanceof ContiguousMemoryManager)) {
            PlatformEnvironment.getManager().showConfirmationAlert("Mode Mismatch", "Switch to Contiguous Memory Mode?",
                "Allocation strategies only apply to Contiguous memory mode.\nSwitching will restart the simulator and reset all running processes.",
                btnPause.getScene().getWindow(), () -> {
                    guiApp.restartInMode(MemoryMode.CONTIGUOUS, () -> loadAllocatorFromFile(selectedFile));
                });
            return;
        }

        try {
            AllocationStrategy customAllocator = PluginLoader.loadCustomAllocator(selectedFile);
            boolean wasRunning = !kernel.isPaused();
            kernel.pause();
            ((ContiguousMemoryManager) currentMemory).setAllocationStrategy(customAllocator);
            if (wasRunning) kernel.resume();
            updateAlgorithmLabels();
            PlatformEnvironment.getManager().showInfoAlert("Success", "Allocator Loaded", 
                "Successfully hot-swapped memory allocator to: " + customAllocator.getClass().getSimpleName(), 
                btnPause.getScene().getWindow());
        } catch (Exception e) {
            FileLogger.log(FileLogger.LogLevel.ERROR, "Failed to load allocator plugin: " + e.getMessage());
            FileLogger.log(e);
            PlatformEnvironment.getManager().showErrorAlert("Import Error", "Failed to load plugin", 
                e.getMessage(), btnPause.getScene().getWindow());
        }
    }

    @FXML
    private void onImportPageReplacementClicked() {
        MemoryManager currentMemory = kernel.getMemory();

        if (!(currentMemory instanceof PagedMemoryManager)) {
            PlatformEnvironment.getManager().showConfirmationAlert("Mode Mismatch", "Switch to Paging Memory Mode?",
                "Page replacement policies only apply to Paging memory mode.\nSwitching will restart the simulator and reset all running processes.",
                btnPause.getScene().getWindow(), () -> {
                    guiApp.restartInMode(MemoryMode.PAGING, this::onImportPageReplacementClicked);
                });
            return;
        }

        PlatformEnvironment.getManager().chooseOpenFile(
            btnPause, "Select Custom Page Replacement JAR", "JAR Files", "*.jar", this::loadReplacementPolicyFromFile);
    }

    private void loadReplacementPolicyFromFile(File selectedFile) {
        MemoryManager currentMemory = kernel.getMemory();
        if (!(currentMemory instanceof PagedMemoryManager)) {
            PlatformEnvironment.getManager().showConfirmationAlert("Mode Mismatch", "Switch to Paging Memory Mode?",
                "Page replacement policies only apply to Paging memory mode.\nSwitching will restart the simulator and reset all running processes.",
                btnPause.getScene().getWindow(), () -> {
                    guiApp.restartInMode(MemoryMode.PAGING, () -> loadReplacementPolicyFromFile(selectedFile));
                });
            return;
        }

        PagedMemoryManager pmm = (PagedMemoryManager) currentMemory;
        try {
            ReplacementPolicy customPolicy = PluginLoader.loadCustomReplacementPolicy(selectedFile);

            // Replay mapped frames so the replacement policy is aware of resident pages
            for (int i = 0; i < pmm.getTotalFrames(); i++) {
                if (pmm.getFrameOwner(i) != null) {
                    customPolicy.onMap(i);
                }
            }

            DemandPager newPager = new DemandPager(pmm, customPolicy);
            boolean wasRunning = !kernel.isPaused();
            kernel.pause();
            pmm.setPager(newPager);
            if (wasRunning) kernel.resume();
            updateAlgorithmLabels();
            PlatformEnvironment.getManager().showInfoAlert("Success", "Policy Loaded", 
                "Successfully hot-swapped page replacement to: " + customPolicy.getClass().getSimpleName(), 
                btnPause.getScene().getWindow());
        } catch (Exception e) {
            FileLogger.log(FileLogger.LogLevel.ERROR, "Failed to load page replacement plugin: " + e.getMessage());
            FileLogger.log(e);
            PlatformEnvironment.getManager().showErrorAlert("Import Error", "Failed to load plugin", 
                e.getMessage(), btnPause.getScene().getWindow());
        }
    }

    @FXML
    public void onManagePluginsClicked() {
        Dialog<Void> dialog = new Dialog<>();
        dialog.setTitle("Manage Plugins");
        dialog.setHeaderText("Installed Components & Dynamic Extension Points");
        if (btnPause != null && btnPause.getScene() != null) {
            dialog.initOwner(btnPause.getScene().getWindow());
        }

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(12);
        grid.setStyle("-fx-padding: 15;");

        // 1. Scheduler
        String schedName = kernel.getScheduler().getClass().getSimpleName();
        Label lblSched = new Label("CPU Scheduler: " + schedName);
        lblSched.setStyle("-fx-font-weight: bold;");
        Button btnImportSched = new Button("Import JAR...");
        btnImportSched.setOnAction(e -> {
            dialog.close();
            onImportSchedulerClicked();
        });
        Button btnResetSched = new Button("Reset to Default");
        btnResetSched.setOnAction(e -> {
            kernel.setScheduler(new RoundRobinScheduler(kernel.getConfig().getTimeSlice()));
            PluginLoader.unloadPlugin(Scheduler.class);
            updateAlgorithmLabels();
            lblSched.setText("CPU Scheduler: RoundRobinScheduler");
        });

        // 2. Memory Allocator
        MemoryManager mem = kernel.getMemory();
        boolean isContiguous = mem instanceof ContiguousMemoryManager;
        String allocName = isContiguous
                ? ((ContiguousMemoryManager) mem).getAllocationStrategy().getClass().getSimpleName()
                : "Disabled (Paging Mode)";
        Label lblAlloc = new Label("Contiguous Allocator: " + allocName);
        lblAlloc.setStyle("-fx-font-weight: bold;");
        Button btnImportAlloc = new Button("Import JAR...");
        btnImportAlloc.setOnAction(e -> {
            dialog.close();
            onImportMemoryAllocatorClicked();
        });
        Button btnResetAlloc = new Button("Reset to Default");
        btnResetAlloc.setDisable(!isContiguous);
        btnResetAlloc.setOnAction(e -> {
            if (isContiguous) {
                ((ContiguousMemoryManager) mem).setAllocationStrategy(new FirstFitStrategy());
                PluginLoader.unloadPlugin(AllocationStrategy.class);
                updateAlgorithmLabels();
                lblAlloc.setText("Contiguous Allocator: FirstFitStrategy");
            }
        });

        // 3. Page Replacement
        boolean isPaging = mem instanceof PagedMemoryManager;
        String replName;
        if (isPaging) {
            Pager pager = ((PagedMemoryManager) mem).getPager();
            replName = (pager instanceof DemandPager && ((DemandPager) pager).getReplacementPolicy() != null)
                    ? ((DemandPager) pager).getReplacementPolicy().getClass().getSimpleName()
                    : (pager != null ? pager.getClass().getSimpleName() : "None");
        } else {
            replName = "Disabled (Contiguous Mode)";
        }
        Label lblRepl = new Label("Page Replacement: " + replName);
        lblRepl.setStyle("-fx-font-weight: bold;");
        Button btnImportRepl = new Button("Import JAR...");
        btnImportRepl.setOnAction(e -> {
            dialog.close();
            onImportPageReplacementClicked();
        });
        Button btnResetRepl = new Button("Reset to Default");
        btnResetRepl.setDisable(!isPaging);
        btnResetRepl.setOnAction(e -> {
            if (isPaging) {
                PagedMemoryManager pmm = (PagedMemoryManager) mem;
                ClockPolicy defaultPolicy = new ClockPolicy(pmm.getTotalFrames());
                for (int i = 0; i < pmm.getTotalFrames(); i++) {
                    if (pmm.getFrameOwner(i) != null) {
                        defaultPolicy.onMap(i);
                    }
                }
                boolean wasRunning = !kernel.isPaused();
                kernel.pause();
                pmm.setPager(new DemandPager(pmm, defaultPolicy));
                if (wasRunning) kernel.resume();
                PluginLoader.unloadPlugin(ReplacementPolicy.class);
                updateAlgorithmLabels();
                lblRepl.setText("Page Replacement: ClockPolicy");
            }
        });

        // 4. Universal Import
        Button btnUniversalImport = new Button("Import Any Plugin JAR (Auto-Detect)...");
        btnUniversalImport.setStyle("-fx-font-weight: bold;");
        btnUniversalImport.setOnAction(e -> {
            dialog.close();
            onUniversalImportClicked();
        });

        grid.add(lblSched, 0, 0);
        grid.add(btnImportSched, 1, 0);
        grid.add(btnResetSched, 2, 0);

        grid.add(lblAlloc, 0, 1);
        grid.add(btnImportAlloc, 1, 1);
        grid.add(btnResetAlloc, 2, 1);

        grid.add(lblRepl, 0, 2);
        grid.add(btnImportRepl, 1, 2);
        grid.add(btnResetRepl, 2, 2);

        grid.add(new Separator(), 0, 3, 3, 1);
        grid.add(btnUniversalImport, 0, 4, 3, 1);

        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    public void onUniversalImportClicked() {
        PlatformEnvironment.getManager().chooseOpenFile(
            btnPause, "Select Plugin JAR", "JAR Files", "*.jar", selectedFile -> {
                try {
                    PluginLoader.PluginManifest manifest = PluginLoader.inspectJar(selectedFile);
                    if (manifest.isEmpty()) {
                        PlatformEnvironment.getManager().showErrorAlert(
                            "Invalid Plugin", "No SPI Services Detected",
                            "The selected JAR contains no META-INF/services entries for Scheduler, Allocator, or ReplacementPolicy.",
                            btnPause.getScene().getWindow());
                        return;
                    }

                    int count = (manifest.hasScheduler() ? 1 : 0)
                            + (manifest.hasAllocator() ? 1 : 0)
                            + (manifest.hasReplacementPolicy() ? 1 : 0);

                    if (count == 1) {
                        if (manifest.hasScheduler()) {
                            loadSchedulerFromFile(selectedFile);
                        } else if (manifest.hasAllocator()) {
                            loadAllocatorFromFile(selectedFile);
                        } else if (manifest.hasReplacementPolicy()) {
                            loadReplacementPolicyFromFile(selectedFile);
                        }
                    } else {
                        List<String> options = new ArrayList<>();
                        if (manifest.hasScheduler()) options.add("CPU Scheduler");
                        if (manifest.hasAllocator()) options.add("Contiguous Allocator");
                        if (manifest.hasReplacementPolicy()) options.add("Page Replacement");

                        ChoiceDialog<String> choice = new ChoiceDialog<>(options.get(0), options);
                        choice.setTitle("Select Plugin Component");
                        choice.setHeaderText("Multiple plugin components found in " + selectedFile.getName());
                        choice.setContentText("Choose component to activate:");
                        if (btnPause != null && btnPause.getScene() != null) {
                            choice.initOwner(btnPause.getScene().getWindow());
                        }
                        choice.showAndWait().ifPresent(selected -> {
                            if ("CPU Scheduler".equals(selected)) {
                                loadSchedulerFromFile(selectedFile);
                            } else if ("Contiguous Allocator".equals(selected)) {
                                loadAllocatorFromFile(selectedFile);
                            } else if ("Page Replacement".equals(selected)) {
                                loadReplacementPolicyFromFile(selectedFile);
                            }
                        });
                    }
                } catch (Exception e) {
                    PlatformEnvironment.getManager().showErrorAlert(
                        "Error", "Plugin Inspection Failed", e.getMessage(), btnPause.getScene().getWindow());
                }
            });
    }

    public void updateAlgorithmLabels() {
        Platform.runLater(() -> {
            if (lblSchedulerTitle != null && kernel != null && kernel.getScheduler() != null) {
                lblSchedulerTitle.setText("Scheduler Queues (" + kernel.getScheduler().getClass().getSimpleName() + ")");
            }
            if (lblMemoryTitle != null && kernel != null) {
                MemoryManager mm = kernel.getMemory();
                String policyName = "Memory";
                if (mm instanceof ContiguousMemoryManager) {
                    policyName = ((ContiguousMemoryManager) mm).getAllocationStrategy().getClass().getSimpleName();
                } else if (mm instanceof PagedMemoryManager) {
                    Pager pager = ((PagedMemoryManager) mm).getPager();
                    if (pager instanceof DemandPager && ((DemandPager) pager).getReplacementPolicy() != null) {
                        policyName = ((DemandPager) pager).getReplacementPolicy().getClass().getSimpleName();
                    } else if (pager != null) {
                        policyName = pager.getClass().getSimpleName();
                    }
                }
                lblMemoryTitle.setText("Memory Visualization (" + policyName + ")");
            }
        });
    }

    private void initializeDashboard() {
        // Logic to create CpuViews and add them to the FXML-injected 'cpuTabs'
        int coreCount = kernel.getConfig().getCoreCount();
        cpuViews = new CpuView[coreCount];
        assemblyViews = new AssemblyView[coreCount];
        dashboardAssemblyContainers = new VBox[coreCount];
        lastTabPids = new int[coreCount];
        java.util.Arrays.fill(lastTabPids, Integer.MIN_VALUE);
        lastTracingEnabled = new boolean[coreCount];

        for (int i = 0; i < coreCount; i++) {
            var cpu = kernel.getCpu(i);
            cpuViews[i] = new CpuView(cpu);
            assemblyViews[i] = new AssemblyView(kernel, cpu, kernel.getMemory());

            // Create placeholder container for this core's AssemblyView in Dashboard
            dashboardAssemblyContainers[i] = new VBox();
            VBox.setVgrow(dashboardAssemblyContainers[i], Priority.ALWAYS);

            // Initialize with AssemblyView in Dashboard by default
            dashboardAssemblyContainers[i].getChildren().setAll(assemblyViews[i]);

            // 1. Wrap the CPU Registers in a ScrollPane so they don't force a massive
            // height
            ScrollPane cpuScroll = new ScrollPane(cpuViews[i]);
            cpuScroll.setFitToWidth(true); // Keeps your responsive grid wrapping active

            // 2. Use a vertical SplitPane instead of a standard VBox
            SplitPane hartSplit = new SplitPane();
            hartSplit.setOrientation(javafx.geometry.Orientation.VERTICAL);

            // Top half: CPU Registers
            VBox topHalf = new VBox(5, cpuScroll);
            VBox.setVgrow(cpuScroll, Priority.ALWAYS);

            // Bottom half: Assembly View (initialized in Dashboard by default)
            VBox bottomHalf = new VBox(5, new Label("Instruction Stream"), dashboardAssemblyContainers[i]);
            VBox.setVgrow(dashboardAssemblyContainers[i], Priority.ALWAYS);

            // Add both halves to the SplitPane and set default sizes (e.g., 40% top, 60%
            // bottom)
            hartSplit.getItems().addAll(topHalf, bottomHalf);
            hartSplit.setDividerPositions(0.4);

            Tab tab = new Tab("Hart " + i, hartSplit);
            tab.setClosable(false);
            cpuTabs.getTabs().add(tab);
        }

        // Add Unified Multi-Hart Execution tab if more than 1 core
        if (coreCount > 1) {
            unifiedAssemblyView = new AssemblyView(kernel, kernel.getCpu(0), kernel.getMemory());
            unifiedAssemblyView.setTargetScope(AssemblyView.ScopeType.ALL_HARTS, -1);
            unifiedAssemblyView.setViewMode("trace");
            VBox unifiedBox = new VBox(unifiedAssemblyView);
            VBox.setVgrow(unifiedAssemblyView, Priority.ALWAYS);
            Tab unifiedTab = new Tab("Unified Trace", unifiedBox);
            unifiedTab.setClosable(false);
            cpuTabs.getTabs().add(unifiedTab);
        }

        // Add Scheduler
        schedulerView = new SchedulerView(kernel);
        schedulerContainer.getChildren().add(schedulerView);
        VBox.setVgrow(schedulerView, Priority.ALWAYS);

        // Add Memory (Dashboard)
        memoryView = new MemoryView(kernel.getMemory(), kernel.getMemoryCoordinator());
        memoryContainer.getChildren().add(memoryView);
        VBox.setVgrow(memoryView, Priority.ALWAYS);

        // Add Memory (Full Tab)
        hexMemoryView = new HexMemoryView(kernel.getMemory());
        memoryTabContainer.getChildren().add(hexMemoryView);
        VBox.setVgrow(hexMemoryView, Priority.ALWAYS);

        // Refresh immediately when switching Hart / Unified Trace tabs
        cpuTabs.getSelectionModel().selectedIndexProperty().addListener((obs, oldVal, newVal) -> updateUI());

        updateAlgorithmLabels();
    }

    @FXML
    private TabPane datapathTabs;

    private PipelineView[] pipelineViews;

    private void initializeDatapath() {
        int coreCount = kernel.getConfig().getCoreCount();
        pipelineViews = new PipelineView[coreCount];
        datapathAssemblyContainers = new VBox[coreCount];

        for (int i = 0; i < coreCount; i++) {
            var cpu = kernel.getCpu(i);
            pipelineViews[i] = new PipelineView(cpu);
            pipelineViews[i].setOnModeToggle(() -> {
                RV32Cpu.ExecutionMode newMode = (cpu.getExecutionMode() == RV32Cpu.ExecutionMode.SINGLE_CYCLE)
                        ? RV32Cpu.ExecutionMode.FIVE_STAGE_PIPELINE
                        : RV32Cpu.ExecutionMode.SINGLE_CYCLE;
                for (int j = 0; j < coreCount; j++) {
                    kernel.getCpu(j).setExecutionMode(newMode);
                }
                for (PipelineView pv : pipelineViews) {
                    if (pv != null) {
                        pv.update();
                    }
                }
            });

            final int coreIndex = i;
            pipelineViews[i].setOnCycleStep(() -> {
                if (assemblyViews != null && coreIndex < assemblyViews.length && assemblyViews[coreIndex] != null) {
                    assemblyViews[coreIndex].update();
                }
                if (unifiedAssemblyView != null) {
                    unifiedAssemblyView.update();
                }
            });

            // Create placeholder container for this core's AssemblyView in Datapath
            datapathAssemblyContainers[i] = new VBox();
            VBox.setVgrow(datapathAssemblyContainers[i], Priority.ALWAYS);

            // 1. Wrap the PipelineView in a ScrollPane
            ScrollPane datapathScroll = new ScrollPane(pipelineViews[i]);
            datapathScroll.setPannable(true);
            datapathScroll.setFitToHeight(true);
            datapathScroll.setFitToWidth(true);

            // 2. Create the SplitPane with HORIZONTAL orientation (side-by-side)
            SplitPane datapathSplit = new SplitPane();
            datapathSplit.setOrientation(javafx.geometry.Orientation.HORIZONTAL);

            // 3. Add the scrollable pipeline view and assembly placeholder
            datapathSplit.getItems().addAll(datapathScroll, datapathAssemblyContainers[i]);

            // 4. Give the pipeline view 70% of the space and the assembly view 30%
            datapathSplit.setDividerPositions(0.7);

            Tab tab = new Tab("Hart " + i, datapathSplit);
            tab.setClosable(false);

            datapathTabs.getTabs().add(tab);
        }

        // Refresh immediately when switching Datapath/Pipeline tabs
        datapathTabs.getSelectionModel().selectedIndexProperty().addListener((obs, oldVal, newVal) -> updateUI());
    }


    @SuppressWarnings("PMD.CloseResource")
    private void initializeConsole() {
        consoleView = new ConsoleView(kernel.getMemory());
        javafx.scene.layout.VBox.setVgrow(consoleView, javafx.scene.layout.Priority.ALWAYS);
        consoleContainer.getChildren().add(consoleView);

        // Pass ConsoleView reference to Kernel for deadlock warnings
        kernel.setConsoleView(consoleView);

        // Redirect System.out and System.err to ConsoleView
        try {
            java.io.PipedOutputStream pipedOut = new java.io.PipedOutputStream();
            java.io.PipedInputStream pipedIn = new java.io.PipedInputStream(pipedOut);

            // Create the connector that links the OS emulator to the terminal UI
            cse311.gui.components.EmulatorTtyConnector connector = 
                new cse311.gui.components.EmulatorTtyConnector(pipedIn, kernel.getMemory());
            consoleView.setTtyConnector(connector);

            // Filter to convert \n to \r\n for JediTermFX
            java.io.OutputStream crlfFilter = new java.io.OutputStream() {
                private int lastByte = -1;
                @Override
                public void write(int b) throws java.io.IOException {
                    if (b == '\n' && lastByte != '\r') {
                        pipedOut.write('\r');
                    }
                    pipedOut.write(b);
                    lastByte = b;
                }

                @Override
                public void write(byte[] b, int off, int len) throws java.io.IOException {
                    int extra = 0;
                    for (int i = 0; i < len; i++) {
                        int current = b[off + i];
                        int prev = (i == 0) ? lastByte : b[off + i - 1];
                        if (current == '\n' && prev != '\r') {
                            extra++;
                        }
                    }

                    if (extra == 0) {
                        pipedOut.write(b, off, len);
                        if (len > 0) {
                            lastByte = b[off + len - 1];
                        }
                        return;
                    }

                    byte[] newB = new byte[len + extra];
                    int j = 0;
                    for (int i = 0; i < len; i++) {
                        int current = b[off + i];
                        int prev = (i == 0) ? lastByte : b[off + i - 1];
                        if (current == '\n' && prev != '\r') {
                            newB[j] = '\r';
                            j++;
                        }
                        newB[j] = (byte) current;
                        j++;
                    }
                    pipedOut.write(newB, 0, newB.length);
                    if (len > 0) {
                        lastByte = b[off + len - 1];
                    }
                }

                @Override
                public void flush() throws java.io.IOException {
                    pipedOut.flush();
                }
            };

            java.io.PrintStream printStream = new java.io.PrintStream(crlfFilter, true);
            System.setOut(printStream);
            System.setErr(printStream);
            cse311.Logger.FileLogger.log(cse311.Logger.FileLogger.LogLevel.INFO, "GUI: Console Output Redirected to JediTermFX.");
        } catch (Exception e) {
            cse311.Logger.FileLogger.log(e);
        }
    }

    private void initializeSidebar() {
        sidebarView = new SidebarView(view -> {
            int coreCount = kernel.getConfig().getCoreCount();

            // Teleport AssemblyViews to the correct location based on navigation
            if ("dashboard".equals(view)) {
                // 1. Teleport Assembly Views to the Dashboard
                for (int i = 0; i < coreCount; i++) {
                    if (assemblyViews[i] != null) {
                        // Clear from datapath container
                        if (datapathAssemblyContainers[i] != null) {
                            datapathAssemblyContainers[i].getChildren().clear();
                        }
                        // Add to dashboard container
                        if (dashboardAssemblyContainers[i] != null) {
                            dashboardAssemblyContainers[i].getChildren().setAll(assemblyViews[i]);
                        }
                    }
                }

                // 2. Show Dashboard
                hideAllViews();
                dashboardPane.setVisible(true);
                dashboardPane.toFront();

            } else if ("datapath".equals(view)) {
                // 1. Teleport Assembly Views to the Datapath
                for (int i = 0; i < coreCount; i++) {
                    if (assemblyViews[i] != null) {
                        // Clear from dashboard container
                        if (dashboardAssemblyContainers[i] != null) {
                            dashboardAssemblyContainers[i].getChildren().clear();
                        }
                        // Add to datapath container
                        if (datapathAssemblyContainers[i] != null) {
                            datapathAssemblyContainers[i].getChildren().setAll(assemblyViews[i]);
                        }
                    }
                }

                // 2. Show Datapath
                hideAllViews();
                datapathTabs.setVisible(true);
                datapathTabs.toFront();

            } else if ("memory".equals(view)) {
                // Memory view doesn't need AssemblyView, just hide everything
                hideAllViews();
                memoryTabContainer.setVisible(true);
                memoryTabContainer.toFront();
            } else if ("screen".equals(view)) {
                hideAllViews();
                if (screenView == null && screenContainer != null) {
                    screenView = new cse311.gui.components.ScreenView(kernel.getMemory().getFramebufferDevice());
                    screenContainer.getChildren().add(screenView);
                    VBox.setVgrow(screenView, Priority.ALWAYS);
                    screenContainer.setMinSize(0, 0);
                    screenContainer.setMaxWidth(Double.MAX_VALUE);
                    screenContainer.setMaxHeight(Double.MAX_VALUE);
                }
                if (screenContainer != null) {
                    screenContainer.setVisible(true);
                    screenContainer.toFront();
                    if (screenView != null) {
                        javafx.application.Platform.runLater(() -> screenView.requestFocus());
                    }
                }
            }

            // Refresh newly visible view and update scoped CPU tracing immediately
            updateUI();
        });
        sidebarContainer.getChildren().add(sidebarView);
    }

    private void hideAllViews() {
        dashboardPane.setVisible(false);
        datapathTabs.setVisible(false);
        memoryTabContainer.setVisible(false);
        if (screenContainer != null) {
            screenContainer.setVisible(false);
        }
    }

    private long lastUiUpdateNano = 0;

    private void startUpdateLoop() {
        uiUpdateTimer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                // When kernel is running at full speed, throttle UI refreshes to ~15 FPS (66ms)
                // to prevent flooding JavaFX application thread and causing lag
                if (!kernel.isPaused()) {
                    if (now - lastUiUpdateNano < 66_000_000L) { // 66 ms
                        return;
                    }
                }
                lastUiUpdateNano = now;
                updateUI();
            }
        };
        uiUpdateTimer.start();
    }

    private void updateUI() {
        // 1. Update Status Label only on state transition
        boolean isPaused = kernel.isPaused();
        if (lastPausedState == null || lastPausedState != isPaused) {
            lastPausedState = isPaused;
            if (isPaused) {
                lblStatus.setText("Status: PAUSED");
                lblStatus.setStyle("-fx-text-fill: red; -fx-font-weight: bold;");
            } else {
                lblStatus.setText("Status: RUNNING");
                lblStatus.setStyle("-fx-text-fill: green;");
            }
        }

        int coreCount = kernel.getConfig().getCoreCount();
        boolean dashboardVisible = dashboardPane != null && dashboardPane.isVisible();
        boolean datapathVisible = datapathTabs != null && datapathTabs.isVisible();
        int selectedCpuTab = (cpuTabs != null) ? cpuTabs.getSelectionModel().getSelectedIndex() : -1;
        int selectedDatapathTab = (datapathTabs != null) ? datapathTabs.getSelectionModel().getSelectedIndex() : -1;

        // 2. Scope CPU tracing to cores that actually need trace recording
        updateTracingState(coreCount, isPaused, dashboardVisible, datapathVisible, selectedCpuTab, selectedDatapathTab);

        // 3. Update only visible views and the currently selected Hart tab
        if (dashboardVisible) {
            // Update tab titles only when a core's running PID changes
            for (int i = 0; i < cpuViews.length; i++) {
                Task task = kernel.getCpu(i).getCurrentTask();
                int pid = (task != null) ? task.getId() : 0;
                if (lastTabPids[i] != pid) {
                    lastTabPids[i] = pid;
                    cpuTabs.getTabs().get(i).setText("Hart " + i + " [PID: " + pid + "]");
                }
            }

            if (selectedCpuTab >= 0 && selectedCpuTab < cpuViews.length) {
                cpuViews[selectedCpuTab].update();
                if (dashboardAssemblyContainers[selectedCpuTab] != null
                        && !dashboardAssemblyContainers[selectedCpuTab].getChildren().isEmpty()) {
                    assemblyViews[selectedCpuTab].update();
                }
            } else if (selectedCpuTab == cpuViews.length && unifiedAssemblyView != null) {
                unifiedAssemblyView.update();
            }

            schedulerView.update();
            memoryView.update();
        }

        if (datapathVisible && selectedDatapathTab >= 0 && selectedDatapathTab < pipelineViews.length) {
            pipelineViews[selectedDatapathTab].update();
            if (datapathAssemblyContainers[selectedDatapathTab] != null
                    && !datapathAssemblyContainers[selectedDatapathTab].getChildren().isEmpty()) {
                assemblyViews[selectedDatapathTab].update();
            }
        }

        if (memoryTabContainer != null && memoryTabContainer.isVisible() && hexMemoryView != null) {
            hexMemoryView.update();
        }
    }

    private void updateTracingState(int coreCount, boolean isPaused, boolean dashboardVisible,
            boolean datapathVisible, int selectedCpuTab, int selectedDatapathTab) {
        boolean slowOrPaused = isPaused || (speedSlider != null && speedSlider.getValue() > 0);
        boolean unifiedTraceSelected = dashboardVisible && selectedCpuTab == coreCount && unifiedAssemblyView != null;

        boolean activeAsmTraceAll = false;
        int activeAsmTraceHart = -1;
        if (dashboardVisible && selectedCpuTab >= 0 && selectedCpuTab < assemblyViews.length
                && assemblyViews[selectedCpuTab] != null && assemblyViews[selectedCpuTab].isTraceModeActive()) {
            AssemblyView.TargetScope scope = assemblyViews[selectedCpuTab].getActiveScope();
            if (scope == null || scope.type == AssemblyView.ScopeType.ALL_HARTS
                    || scope.type == AssemblyView.ScopeType.TASK) {
                activeAsmTraceAll = true;
            } else {
                activeAsmTraceHart = scope.id;
            }
        }

        for (int i = 0; i < coreCount; i++) {
            boolean desired = slowOrPaused
                    || unifiedTraceSelected
                    || activeAsmTraceAll
                    || (i == activeAsmTraceHart)
                    || (datapathVisible && i == selectedDatapathTab);
            if (lastTracingEnabled == null || lastTracingEnabled[i] != desired) {
                kernel.getCpu(i).setTracingEnabled(desired);
                if (lastTracingEnabled != null) {
                    lastTracingEnabled[i] = desired;
                }
            }
        }
    }

    public void shutdown() {
        if (uiUpdateTimer != null) {
            uiUpdateTimer.stop();
        }
        if (hexMemoryView != null) {
            hexMemoryView.shutdown();
        }
        if (screenView != null) {
            screenView.stop();
        }
        if (consoleView != null) {
            consoleView.close();
        }
        if (kernel != null) {
            kernel.stop();
        }
    }
}
