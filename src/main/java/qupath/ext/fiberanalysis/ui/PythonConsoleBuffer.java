package qupath.ext.fiberanalysis.ui;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The lines of a Python console window, without the window: takes lines from any thread,
 * keeps the newest {@link #MAX_LINES}, and tells one listener what to draw.
 *
 * <h2>COPIED BETWEEN REPOS -- keep the copies identical</h2>
 *
 * <p>Shared by copy; {@code tools/check_appose_copies.py} keeps the copies together and
 * {@code claude-reports/design/appose/SHARED_COPIES.md} records why each change was made.
 * Each extension keeps its own {@code PythonConsoleWindow} and gives it one of these.
 *
 * <p>No JavaFX in this class. The window passes its scheduler ({@code Platform::runLater});
 * when that throws {@link IllegalStateException} because there is no toolkit (a QuPath script
 * run), lines are still kept, up to the same limit, and nothing is thrown at the caller.
 */
public final class PythonConsoleBuffer {

    /** The most lines kept; older ones are dropped. */
    public static final int MAX_LINES = 10_000;

    /** How many extra lines are dropped once the limit is passed, so trimming is not per line. */
    static final int TRIM_LINES = 2_000;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    /**
     * What one flush changed.
     *
     * @param appended the new text, each line ending in a line break; empty when none
     * @param trimmed  true when old lines were dropped, so the view must be redrawn from
     *                 {@link PythonConsoleBuffer#text()} and cannot just append
     */
    public record Change(String appended, boolean trimmed) {}

    private final Consumer<Runnable> scheduler;
    private final ConcurrentLinkedDeque<String> pending = new ConcurrentLinkedDeque<>();
    private final AtomicInteger pendingCount = new AtomicInteger();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private volatile boolean schedulerUnavailable;
    private volatile Consumer<Change> listener;

    /**
     * @param scheduler runs a task on the thread that owns the view; may throw
     *                  {@link IllegalStateException} when there is none
     */
    public PythonConsoleBuffer(Consumer<Runnable> scheduler) {
        this.scheduler = scheduler;
    }

    /**
     * Sets who draws the lines. Called on the view's thread with each flush's change.
     *
     * @param listener the view, or null for none
     */
    public void setListener(Consumer<Change> listener) {
        this.listener = listener;
    }

    /**
     * Adds a line, stamped with the time, from any thread. Never throws and never blocks.
     *
     * @param message the line; null is ignored
     * @return the line as kept, with its time stamp (for a file log); null when ignored
     */
    public String append(String message) {
        if (message == null) {
            return null;
        }
        String stamped = "[" + LocalTime.now().format(TIME_FMT) + "] " + message;
        pending.addLast(stamped);
        if (pendingCount.incrementAndGet() > MAX_LINES && pending.pollFirst() != null) {
            pendingCount.decrementAndGet();
        }
        if (schedulerUnavailable || !flushScheduled.compareAndSet(false, true)) {
            return stamped;
        }
        try {
            scheduler.accept(this::flush);
        } catch (IllegalStateException noToolkit) {
            schedulerUnavailable = true;
            flushScheduled.set(false);
        }
        return stamped;
    }

    /**
     * Moves waiting lines into the kept lines, drops the oldest past the limit, and tells the
     * listener. The view calls this itself when it is first shown, which also picks up lines
     * that arrived while there was no toolkit.
     *
     * @return what changed
     */
    public Change flush() {
        flushScheduled.set(false);
        schedulerUnavailable = false;
        Change change;
        synchronized (lines) {
            StringBuilder appended = new StringBuilder();
            String line;
            while ((line = pending.pollFirst()) != null) {
                pendingCount.decrementAndGet();
                lines.addLast(line);
                appended.append(line).append('\n');
            }
            boolean trimmed = false;
            if (lines.size() > MAX_LINES) {
                int drop = Math.min(lines.size(), lines.size() - MAX_LINES + TRIM_LINES);
                for (int i = 0; i < drop; i++) {
                    lines.removeFirst();
                }
                trimmed = true;
            }
            change = new Change(appended.toString(), trimmed);
        }
        Consumer<Change> view = listener;
        if (view != null && (change.trimmed() || !change.appended().isEmpty())) {
            view.accept(change);
        }
        return change;
    }

    /** Drops every line, kept and waiting. */
    public void clear() {
        synchronized (lines) {
            lines.clear();
            while (pending.pollFirst() != null) {
                pendingCount.decrementAndGet();
            }
        }
    }

    /** The kept lines, oldest first. */
    public List<String> lines() {
        synchronized (lines) {
            return new ArrayList<>(lines);
        }
    }

    /** How many lines are kept. */
    public int lineCount() {
        synchronized (lines) {
            return lines.size();
        }
    }

    /** How many lines wait for the next flush. */
    int pendingCount() {
        return pendingCount.get();
    }

    /**
     * The kept lines as one text.
     *
     * @param lineSeparator what ends each line: {@code "\n"} for a text area, the platform's
     *                      separator for a file
     */
    public String text(String lineSeparator) {
        synchronized (lines) {
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                sb.append(line).append(lineSeparator);
            }
            return sb.toString();
        }
    }

    /** The kept lines as the text of a text area. */
    public String text() {
        return text("\n");
    }
}
