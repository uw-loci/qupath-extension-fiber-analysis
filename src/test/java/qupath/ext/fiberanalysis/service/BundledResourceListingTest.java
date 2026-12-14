package qupath.ext.fiberanalysis.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The bundled Python package is listed from the extension jar wherever the jar is installed. */
class BundledResourceListingTest {

    private static final String PREFIX = "pfx/";

    @TempDir
    Path tmp;

    /** A jar with a pfx/ directory entry, one known file and one file only a listing finds. */
    private Path jarIn(String folderName) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve(folderName));
        Path jar = dir.resolve("ext.jar");
        try (OutputStream os = Files.newOutputStream(jar);
                JarOutputStream jos = new JarOutputStream(os)) {
            jos.putNextEntry(new JarEntry(PREFIX));
            jos.closeEntry();
            for (String name : List.of("known.py", "sub/listed_only.py")) {
                jos.putNextEntry(new JarEntry(PREFIX + name));
                jos.write("x = 1\n".getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
        return jar;
    }

    private void assertListed(String folderName) throws Exception {
        Path jar = jarIn(folderName);
        try (URLClassLoader cl = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            assertThat(ApposeFiberService.listResourcesUnder(cl, PREFIX, List.of("known.py")))
                    .containsExactlyInAnyOrder(PREFIX + "known.py", PREFIX + "sub/listed_only.py");
        }
    }

    @Test
    void aJarInAFolderWithASpaceIsListed() throws Exception {
        assertListed("a b");
    }

    @Test
    void aJarInAFolderWithAPercentSignIsListed() throws Exception {
        assertListed("100%done");
    }

    @Test
    void aJarInAFolderWithANonAsciiNameIsListed() throws Exception {
        // e-acute and O-slash, built from code points to keep this file ASCII.
        assertListed("Jos" + (char) 0xE9 + " " + (char) 0xD8);
    }

    @Test
    void aJarInAPlainFolderIsListed() throws Exception {
        assertListed("plain");
    }

    @Test
    void aJarThatCannotBeOpenedStillGivesTheKnownFiles() throws Exception {
        Path jar = jarIn("plain2");
        URL missing = new URL("jar:" + tmp.resolve("gone.jar").toUri() + "!/" + PREFIX);
        try (URLClassLoader real = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            ClassLoader cl = new ClassLoader(null) {
                @Override
                public URL getResource(String name) {
                    return real.getResource(name);
                }

                @Override
                public Enumeration<URL> getResources(String name) {
                    return Collections.enumeration(List.of(missing));
                }
            };
            assertThat(ApposeFiberService.listResourcesUnder(cl, PREFIX, List.of("known.py")))
                    .containsExactly(PREFIX + "known.py");
        }
    }
}
