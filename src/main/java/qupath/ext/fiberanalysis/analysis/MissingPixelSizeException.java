/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.analysis;

/** A run refused because an image has no pixel size; the message is for the user. */
public final class MissingPixelSizeException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** What the user can do about it, appended to every refusal. */
    static final String REMEDY = "Set the pixel size of the image (Image tab), or untick 'Use image pixel size'"
            + " in the Run dialog and enter one.";

    /** @param message what has no pixel size, as shown to the user */
    public MissingPixelSizeException(String message) {
        super(message);
    }
}
