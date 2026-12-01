package cse311.gui.components;

import cse311.kernel.Kernel;
import cse311.kernel.process.Task;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.control.ListView;
import javafx.scene.layout.VBox;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@SuppressWarnings("PMD.AvoidLiteralsInIfCondition")
public class SchedulerView extends VBox {

    private final Kernel kernel;

    @FXML
    private ListView<String> readyList;
    @FXML
    private ListView<String> ioList;
    @FXML
    private ListView<String> sleepList;
    @FXML
    private ListView<String> cvWaitList;

    private long lastReadyFingerprint = Long.MIN_VALUE;
    private long lastIoFingerprint = Long.MIN_VALUE;
    private long lastSleepFingerprint = Long.MIN_VALUE;
    private long lastCvFingerprint = Long.MIN_VALUE;

    public SchedulerView(Kernel kernel) {
        this.kernel = kernel;

        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/SchedulerView.fxml"));
        loader.setRoot(this);
        loader.setController(this);

        try {
            loader.load();
        } catch (IOException e) {
            throw new RuntimeException("Failed to load SchedulerView.fxml", e);
        }
    }

    public void update() {
        if (kernel == null) {
            return;
        }

        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::update);
            return;
        }

        Collection<Task> readyTasks = kernel.getReadyQueue();
        long readyFp = computeQueueFingerprint(readyTasks);
        if (readyFp != lastReadyFingerprint) {
            lastReadyFingerprint = readyFp;
            updateList(readyList, readyTasks);
        }

        Collection<Task> ioTasks = kernel.getIoWaitQueue();
        long ioFp = computeQueueFingerprint(ioTasks);
        if (ioFp != lastIoFingerprint) {
            lastIoFingerprint = ioFp;
            updateList(ioList, ioTasks);
        }

        Collection<Task> sleepTasks = kernel.getSleepWaitQueue();
        long sleepFp = computeQueueFingerprint(sleepTasks);
        if (sleepFp != lastSleepFingerprint) {
            lastSleepFingerprint = sleepFp;
            updateList(sleepList, sleepTasks);
        }

        Collection<Task> cvTasks = kernel.getConditionVariableWaitQueue();
        long cvFp = computeQueueFingerprint(cvTasks);
        if (cvFp != lastCvFingerprint) {
            lastCvFingerprint = cvFp;
            updateCvWaitList(cvTasks);
        }
    }

    private static long computeQueueFingerprint(Collection<Task> tasks) {
        if (tasks == null) {
            return 0L;
        }
        long hash = 1469598103934665603L;
        int count = 0;
        for (Task t : tasks) {
            if (t == null) {
                continue;
            }
            count++;
            hash ^= t.getId();
            hash *= 1099511628211L;
            hash ^= t.getTgid();
            hash *= 1099511628211L;
            hash ^= (t.getState() != null ? t.getState().ordinal() : -1);
            hash *= 1099511628211L;
        }
        hash ^= count;
        return hash;
    }

    private void updateList(ListView<String> listView, Collection<Task> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            if (!listView.getItems().isEmpty()) {
                listView.getItems().clear();
            }
            return;
        }

        // Group threads by TGID for better visualization
        Map<Integer, List<Task>> groups = new HashMap<>();
        for (Task task : tasks) {
            int tgid = task.getTgid();
            groups.computeIfAbsent(tgid, k -> new ArrayList<>()).add(task);
        }

        // Build formatted list with grouping
        List<String> items = new ArrayList<>();
        for (Map.Entry<Integer, List<Task>> entry : groups.entrySet()) {
            int tgid = entry.getKey();
            List<Task> groupTasks = entry.getValue();

            // Sort threads within group by PID
            groupTasks.sort((a, b) -> Integer.compare(a.getId(), b.getId()));

            // Add header for thread groups with multiple threads
            if (groupTasks.size() > 1) {
                items.add(String.format("[Thread Group TGID=%d] (%d threads)", tgid, groupTasks.size()));
                for (Task task : groupTasks) {
                    items.add(String.format("  +-- PID %d [%s] (%s)", task.getId(), task.getName(), task.getState()));
                }
            } else {
                // Single thread/process - show normally
                Task task = groupTasks.get(0);
                items.add(String.format("PID %d [%s] (%s)", task.getId(), task.getName(), task.getState()));
            }
        }

        if (!listView.getItems().equals(items)) {
            listView.getItems().setAll(items);
        }
    }

    private void updateCvWaitList(Collection<Task> cvWaitTasks) {
        if (cvWaitTasks == null || cvWaitTasks.isEmpty()) {
            if (!cvWaitList.getItems().isEmpty()) {
                cvWaitList.getItems().clear();
            }
            return;
        }

        List<String> items = new ArrayList<>(cvWaitTasks.size());
        for (Task t : cvWaitTasks) {
            items.add(String.format("PID %d [%s] (WAITING on CV)", t.getId(), t.getName()));
        }

        if (!cvWaitList.getItems().equals(items)) {
            cvWaitList.getItems().setAll(items);
        }
    }
}
