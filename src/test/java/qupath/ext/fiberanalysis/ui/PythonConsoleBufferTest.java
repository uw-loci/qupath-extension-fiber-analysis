package qupath.ext.fiberanalysis.ui;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The console's lines: bounded, coalesced, and safe with no JavaFX toolkit.
 *
 * <p>COPIED BETWEEN REPOS together with {@link PythonConsoleBuffer}; see
 * {@code tools/check_appose_copies.py}.
 */
class PythonConsoleBufferTest {

    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<PythonConsoleBuffer.Change> drawn = new ArrayList<>();

    private PythonConsoleBuffer buffer() {
        PythonConsoleBuffer b = new PythonConsoleBuffer(scheduled::add);
        b.setListener(drawn::add);
        return b;
    }

    private static String message(String line) {
        return line.substring(line.indexOf("] ") + 2);
    }

    @Test
    void aLineIsStampedAndReachesTheViewOnTheNextFlush() {
        PythonConsoleBuffer b = buffer();
        String stamped = b.append("hello");
        assertTrue(stamped.endsWith("] hello"), stamped);
        assertEquals(0, b.lineCount(), "nothing is drawn off the view's thread");
        scheduled.remove(0).run();
        assertEquals(1, drawn.size());
        assertTrue(
                drawn.get(0).appended().matches("\\[\\d\\d:\\d\\d:\\d\\d] hello\n"),
                drawn.get(0).appended());
        assertFalse(drawn.get(0).trimmed());
        assertEquals(drawn.get(0).appended(), b.text());
    }

    @Test
    void manyLinesBeforeAFlushScheduleOneFlushAndArriveAsOneAppend() {
        PythonConsoleBuffer b = buffer();
        for (int i = 0; i < 500; i++) {
            b.append("line " + i);
        }
        assertEquals(1, scheduled.size());
        scheduled.remove(0).run();
        assertEquals(1, drawn.size());
        assertEquals(500, b.lineCount());
        b.append("after");
        assertEquals(1, scheduled.size(), "a new line after a flush schedules the next one");
    }

    @Test
    void aFlushOnlyHandsOverTheNewLines() {
        PythonConsoleBuffer b = buffer();
        b.append("first");
        scheduled.remove(0).run();
        b.append("second");
        scheduled.remove(0).run();
        assertEquals("second", message(drawn.get(1).appended().strip()));
        assertEquals(2, b.lineCount());
    }

    @Test
    void theKeptLinesNeverPassTheLimitAndTheViewIsToldToRedraw() {
        PythonConsoleBuffer b = buffer();
        for (int i = 0; i < PythonConsoleBuffer.MAX_LINES; i++) {
            b.append("old " + i);
        }
        scheduled.remove(0).run();
        assertFalse(drawn.get(0).trimmed());
        b.append("newest");
        scheduled.remove(0).run();
        assertTrue(drawn.get(1).trimmed());
        assertEquals(PythonConsoleBuffer.MAX_LINES - PythonConsoleBuffer.TRIM_LINES, b.lineCount());
        List<String> lines = b.lines();
        assertEquals("newest", message(lines.get(lines.size() - 1)));
    }

    @Test
    void withNoToolkitNothingIsThrownAndTheWaitingLinesStayBounded() {
        PythonConsoleBuffer b = new PythonConsoleBuffer(task -> {
            throw new IllegalStateException("Toolkit not initialized");
        });
        assertDoesNotThrow(() -> {
            for (int i = 0; i < 3 * PythonConsoleBuffer.MAX_LINES; i++) {
                b.append("line " + i);
            }
        });
        assertEquals(PythonConsoleBuffer.MAX_LINES, b.pendingCount());
        b.flush();
        List<String> lines = b.lines();
        assertEquals(PythonConsoleBuffer.MAX_LINES, lines.size());
        assertEquals("line " + (3 * PythonConsoleBuffer.MAX_LINES - 1), message(lines.get(lines.size() - 1)));
    }

    @Test
    void aViewShownLaterFlushesItselfAndSchedulingWorksAgain() {
        List<Runnable> later = new ArrayList<>();
        boolean[] toolkit = {false};
        PythonConsoleBuffer b = new PythonConsoleBuffer(task -> {
            if (!toolkit[0]) {
                throw new IllegalStateException("Toolkit not initialized");
            }
            later.add(task);
        });
        b.append("before the window");
        toolkit[0] = true;
        b.flush();
        assertEquals(1, b.lineCount());
        b.append("after the window");
        assertEquals(1, later.size());
    }

    @Test
    void clearDropsKeptAndWaitingLinesAndNullIsIgnored() {
        PythonConsoleBuffer b = buffer();
        b.append("kept");
        scheduled.remove(0).run();
        b.append("waiting");
        b.append(null);
        b.clear();
        b.flush();
        assertEquals(0, b.lineCount());
        assertEquals("", b.text());
    }

    @Test
    void textForAFileUsesTheGivenLineSeparator() {
        PythonConsoleBuffer b = buffer();
        b.append("a");
        b.append("b");
        b.flush();
        assertEquals(2, b.text("\r\n").split("\r\n").length);
        assertTrue(b.text("\r\n").endsWith("b\r\n"));
    }
}
