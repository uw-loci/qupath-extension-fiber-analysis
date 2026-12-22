package qupath.ext.fiberanalysis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An analysis made of several Python tasks reads as running for its whole length, so the
 * environment is not rebuilt in the gap between two tasks.
 */
class JobScopeTest {

    @Test
    void aJobIsBusyBetweenItsTasksAndFreeAfterItEvenWhenItFails() {
        ApposeFiberService service = ApposeFiberService.getInstance();
        assertFalse(service.isBusy());
        service.runAsJob("Fiber analysis", () -> {
            assertTrue(service.isBusy(), "busy although no task is running at this moment");
            assertEquals("Fiber analysis", service.getBusyScript());
        });
        assertFalse(service.isBusy());
        assertThrows(
                IllegalStateException.class,
                () -> service.runAsJob("Fiber analysis", () -> {
                    throw new IllegalStateException("job failed");
                }));
        assertFalse(service.isBusy());
    }

    /** Read from the source: each job thread is started from a dialog and cannot be run here. */
    @Test
    void everyMultiTaskJobThreadRunsAsAJob() throws IOException {
        List<String> files = List.of(
                "analysis/FiberAnalysisWorkflow.java",
                "analysis/FiberAnalysisBatchDialog.java",
                "analysis/FiberDensityMapWorkflow.java",
                "analysis/FiberCalibrationDialog.java",
                "classifier/FiberWindowApplyDialog.java",
                "classifier/FiberWindowTrainDialog.java");
        for (String file : files) {
            String src = Files.readString(Path.of("src/main/java/qupath/ext/fiberanalysis", file));
            assertTrue(src.contains(".runAsJob("), file + " starts its job without a job-level scope");
        }
    }
}
