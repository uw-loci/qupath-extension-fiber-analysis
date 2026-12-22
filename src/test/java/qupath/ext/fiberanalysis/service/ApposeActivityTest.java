/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Whether the worker is busy, and what a refused environment change says.
 *
 * <p>COPIED BETWEEN REPOS together with {@link ApposeActivity}; see
 * {@code tools/check_appose_copies.py}.
 */
class ApposeActivityTest {

    @Test
    void nothingRunningMeansNoRefusal() {
        ApposeActivity activity = new ApposeActivity();
        assertFalse(activity.isBusy());
        assertNull(activity.runningName());
        assertNull(ApposeActivity.refusal("rebuild the Python environment", activity.runningName()));
    }

    @Test
    void aRunningTaskIsNamedInTheRefusalUntilItsScopeCloses() {
        ApposeActivity activity = new ApposeActivity();
        try (ApposeActivity.Scope task = activity.begin("run_polarity")) {
            assertTrue(activity.isBusy());
            assertEquals(
                    "Cannot delete the Python environment while 'run_polarity' is running. "
                            + "Wait for it to finish, or cancel it, and try again.",
                    ApposeActivity.refusal("delete the Python environment", activity.runningName()));
        }
        assertFalse(activity.isBusy());
    }

    @Test
    void aJobStaysBusyBetweenItsTasksAndAFailedTaskStillEnds() {
        ApposeActivity activity = new ApposeActivity();
        try (ApposeActivity.Scope job = activity.begin("Batch analysis")) {
            try (ApposeActivity.Scope first = activity.begin("task 1")) {
                assertEquals("Batch analysis", activity.runningName());
            }
            assertTrue(activity.isBusy(), "busy in the gap between two tasks of one job");
            assertThrows(IllegalStateException.class, () -> {
                try (ApposeActivity.Scope second = activity.begin("task 2")) {
                    throw new IllegalStateException("task failed");
                }
            });
            assertEquals("Batch analysis", activity.runningName());
        }
        assertFalse(activity.isBusy());
    }

    @Test
    void closingTwiceEndsOnlyOneOfTwoTasksWithTheSameName() {
        ApposeActivity activity = new ApposeActivity();
        ApposeActivity.Scope a = activity.begin("run_polarity");
        ApposeActivity.Scope b = activity.begin("run_polarity");
        a.close();
        a.close();
        assertTrue(activity.isBusy());
        b.close();
        assertFalse(activity.isBusy());
    }
}
