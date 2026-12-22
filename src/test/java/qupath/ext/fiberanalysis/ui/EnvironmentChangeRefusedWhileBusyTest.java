package qupath.ext.fiberanalysis.ui;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The environment is not rebuilt, deleted or switched under a running analysis: each entry
 * point asks whether something is running before it stops the worker.
 *
 * <p>Read from the source, because the methods open dialogs and cannot be called from a test.
 */
class EnvironmentChangeRefusedWhileBusyTest {

    private static void assertAsksFirst(String file, String signature, String stop) throws IOException {
        String src = Files.readString(Path.of(file)).replace("\r\n", "\n");
        int at = src.indexOf(signature);
        assertTrue(at >= 0, signature + " not found in " + file);
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        int asked = body.indexOf("refusedWhileBusy(");
        int stops = body.indexOf(stop);
        assertTrue(stops >= 0, stop + " is no longer in " + signature);
        assertTrue(asked >= 0 && asked < stops, "refusedWhileBusy must be asked before " + stop + " in " + signature);
        assertTrue(src.contains("getBusyScript()"), "the refusal must name what is running");
    }

    @Test
    void rebuildAsksFirstAndConfirms() throws IOException {
        assertAsksFirst(
                "src/main/java/qupath/ext/fiberanalysis/ui/SetupEnvironmentDialog.java",
                "private void confirmAndRebuild(",
                "runBuild(true)");
    }

    @Test
    void rebuildIsConfirmedBeforeAnythingIsDeleted() throws IOException {
        String src = Files.readString(Path.of("src/main/java/qupath/ext/fiberanalysis/ui/SetupEnvironmentDialog.java"))
                .replace("\r\n", "\n");
        int at = src.indexOf("private void confirmAndRebuild(");
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        int confirm = body.indexOf("showConfirmDialog(");
        assertTrue(confirm >= 0 && confirm < body.indexOf("runBuild(true)"), "Rebuild must ask before it runs");
        assertTrue(
                src.contains("rebuildButton.setOnAction(e -> confirmAndRebuild())"),
                "the Rebuild button must go through the confirmation");
    }
}
