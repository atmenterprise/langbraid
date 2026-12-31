// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.appsthatmatter.langbraid.core.run.RunId;

class FileContentStoreTest {

    private static final RunId RUN = new RunId("../../escape");

    @TempDir
    private Path temporary;
    private Path directory;
    private ContentStore store;

    @BeforeEach
    void createStore() {
        directory = temporary.resolve("new/content");
        store = new FileContentStore(directory);
    }

    @Test
    void writesOnlyInsideItsDirectoryAndLeavesNoTemporaryFiles() throws IOException {
        ContentRef ref = store.save(RUN, "text");
        store.save(RUN, "text");
        Path run = onlyFileIn(directory);
        assertEquals("text", Files.readString(run.resolve(ref.id())));
        assertEquals(run.resolve(ref.id()), onlyFileIn(run));
        assertEquals(temporary.resolve("new"), onlyFileIn(temporary));
        store.delete(RUN);
        assertEquals(List.of(), filesIn(directory));
    }

    @Test
    void anotherStoreReadsTheSameDirectory() {
        ContentRef ref = store.save(RUN, "text");
        assertEquals("text", new FileContentStore(directory).read(RUN, ref));
    }

    @Test
    void onlyTheOwnerCanRead() throws IOException {
        assumePosix();
        ContentRef ref = store.save(RUN, "text");
        Path run = onlyFileIn(directory);
        assertEquals("rwx------", permissions(directory));
        assertEquals("rwx------", permissions(run));
        assertEquals("rw-------", permissions(run.resolve(ref.id())));
    }

    /** A crash can leave part of a file, but never under its real name. */
    @Test
    void deletesWhatACrashLeftBehind() throws IOException {
        ContentRef ref = store.save(RUN, "text");
        Files.writeString(onlyFileIn(directory).resolve(ref.id() + ".x.tmp"), "te");
        assertEquals("text", store.read(RUN, ref));
        store.delete(RUN);
        assertEquals(List.of(), filesIn(directory));
    }

    @Test
    void noticesDamagedFiles() throws IOException {
        ContentRef ref = store.save(RUN, "a\u20ac");
        Path file = onlyFileIn(directory).resolve(ref.id());
        Files.write(file, new byte[] {'a', (byte) 0x82, (byte) 0x82, (byte) 0x82});
        assertThrows(ChangedContentException.class, () -> store.read(RUN, ref));
        assertThrows(ChangedContentException.class, () -> store.read(RUN, ref, 0, 4));
        Files.delete(file);
        assertThrows(MissingContentException.class, () -> store.read(RUN, ref));
    }

    @Test
    void refusesALinkInPlaceOfAFile() throws IOException {
        assumePosix();
        ContentRef ref = store.save(RUN, "text");
        Path file = onlyFileIn(directory).resolve(ref.id());
        Path outside = Files.writeString(temporary.resolve("outside"), "text");
        Files.delete(file);
        Files.createSymbolicLink(file, outside);
        assertFailsClearly(() -> store.read(RUN, ref));
        // Saving and deleting replace the link, not what it points to.
        store.save(RUN, "text");
        assertFalse(Files.isSymbolicLink(file));
        Files.delete(file);
        Files.createSymbolicLink(file, outside);
        store.delete(RUN);
        assertEquals("text", Files.readString(outside));
    }

    @Test
    void refusesALinkInPlaceOfARunsDirectory() throws IOException {
        assumePosix();
        ContentRef ref = store.save(RUN, "text");
        Path run = onlyFileIn(directory);
        Path outside = Files.move(run, temporary.resolve("outside"));
        Files.createSymbolicLink(run, outside);
        assertFailsClearly(() -> store.read(RUN, ref));
        assertFailsClearly(() -> store.save(RUN, "more"));
        assertFailsClearly(() -> store.delete(RUN));
        assertEquals(List.of(outside.resolve(ref.id())), filesIn(outside));
    }

    @Test
    void failsClearlyWhenItCannotWrite() throws IOException {
        assumePosix();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(Files.isWritable(directory), "This user can write anywhere");
            assertFailsClearly(() -> store.save(RUN, "text"));
            assertThrows(ContentStoreException.class,
                    () -> new FileContentStore(directory.resolve("more")));
        } finally {
            Files.setPosixFilePermissions(
                    directory, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** Hashing the ID with replacement characters would let two runs share a directory. */
    @Test
    void refusesARunIdThatHasNoEncoding() {
        assertFailsClearly(() -> store.save(new RunId("\ud83d"), "text"));
    }

    /** An outage must not look like missing or changed content. */
    private static void assertFailsClearly(Runnable action) {
        ContentStoreException e = assertThrows(ContentStoreException.class, action::run);
        assertEquals(ContentStoreException.class, e.getClass());
        assertTrue(e.getMessage().contains(" of run "), e.getMessage());
    }

    private void assumePosix() {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    private static String permissions(Path path) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
    }

    private static Path onlyFileIn(Path directory) throws IOException {
        List<Path> files = filesIn(directory);
        assertEquals(1, files.size(), files::toString);
        return files.getFirst();
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
