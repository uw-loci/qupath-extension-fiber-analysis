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

import java.util.ArrayList;
import java.util.List;

/**
 * What a service's Python worker is doing now, so that the environment is not rebuilt or
 * deleted under a running analysis.
 *
 * <h2>COPIED BETWEEN REPOS -- keep the copies identical</h2>
 *
 * <p>Same arrangement as {@link ApposeSupport}: copied into each Appose extension,
 * {@code tools/check_appose_copies.py} keeps the copies together, and
 * {@code claude-reports/design/appose/SHARED_COPIES.md} records why each change was made.
 *
 * <p>Use: the service keeps one instance and wraps every task (and any longer job made of
 * several tasks) in {@code try (ApposeActivity.Scope s = activity.begin(name)) { ... }}. The
 * window that rebuilds or deletes the environment asks {@link #refusal} first.
 */
public final class ApposeActivity {

    /** One running task or job; closing it ends it. */
    public final class Scope implements AutoCloseable {
        private final String what;
        private boolean closed;

        private Scope(String what) {
            this.what = what;
        }

        @Override
        public void close() {
            synchronized (running) {
                if (!closed) {
                    closed = true;
                    running.remove(what);
                }
            }
        }
    }

    private final List<String> running = new ArrayList<>();

    /**
     * Marks a task or job as running until the returned scope is closed.
     *
     * @param what a short name a person can recognize, e.g. the script name
     * @return the scope to close when it ends
     */
    public Scope begin(String what) {
        String name = what == null || what.isBlank() ? "a task" : what;
        synchronized (running) {
            running.add(name);
        }
        return new Scope(name);
    }

    /** Whether anything is running. */
    public boolean isBusy() {
        synchronized (running) {
            return !running.isEmpty();
        }
    }

    /** The name of what has been running longest, or null when nothing is. */
    public String runningName() {
        synchronized (running) {
            return running.isEmpty() ? null : running.get(0);
        }
    }

    /**
     * The message for refusing an environment change while something runs.
     *
     * @param action  what was asked, in the infinitive, e.g. {@code "rebuild the Python environment"}
     * @param running the name of what is running, or null when nothing is
     * @return the message to show, or null when the change may go ahead
     */
    public static String refusal(String action, String running) {
        if (running == null) {
            return null;
        }
        return "Cannot " + action + " while '" + running + "' is running. "
                + "Wait for it to finish, or cancel it, and try again.";
    }
}
