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

import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.projects.ProjectImageEntry;

/** Project entries for tests: each read opens a new in-memory server that records being closed. */
public final class FakeEntries {

    private FakeEntries() {}

    /** An in-memory server that records {@link #close()}. */
    public static final class TrackedServer extends WrappedBufferedImageServer {
        private volatile boolean closed;

        TrackedServer(String name, double pixelSizeUm) {
            super(name, new BufferedImage(64, 64, BufferedImage.TYPE_BYTE_GRAY));
            if (pixelSizeUm > 0) {
                setMetadata(new ImageServerMetadata.Builder(getMetadata())
                        .pixelSizeMicrons(pixelSizeUm, pixelSizeUm)
                        .build());
            }
        }

        @Override
        public void close() {
            closed = true;
        }

        /** @return true once closed */
        public boolean isClosed() {
            return closed;
        }
    }

    /** A fake entry and every server its reads opened. */
    public record Fake(ProjectImageEntry<BufferedImage> entry, List<TrackedServer> opened) {
        /** @return true when at least one server was opened and all of them were closed */
        public boolean allClosed() {
            return !opened.isEmpty() && opened.stream().allMatch(TrackedServer::isClosed);
        }
    }

    /**
     * @param name        image name
     * @param pixelSizeUm pixel size in um, or 0 for none
     * @return an entry whose {@code readImageData()} opens a new tracked server each time
     */
    @SuppressWarnings("unchecked")
    public static Fake entry(String name, double pixelSizeUm) {
        List<TrackedServer> opened = new ArrayList<>();
        Object proxy = Proxy.newProxyInstance(
                FakeEntries.class.getClassLoader(), new Class<?>[] {ProjectImageEntry.class}, (p, method, args) -> {
                    switch (method.getName()) {
                        case "readImageData":
                            TrackedServer server = new TrackedServer(name, pixelSizeUm);
                            opened.add(server);
                            return new ImageData<BufferedImage>(server);
                        case "readHierarchy":
                            return new qupath.lib.objects.hierarchy.PathObjectHierarchy();
                        case "getImageName":
                        case "toString":
                            return name;
                        case "getID":
                            return "id-" + name;
                        case "equals":
                            return p == args[0];
                        case "hashCode":
                            return System.identityHashCode(p);
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
        return new Fake((ProjectImageEntry<BufferedImage>) proxy, opened);
    }
}
