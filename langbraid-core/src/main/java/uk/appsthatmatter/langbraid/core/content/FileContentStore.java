// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps content in files: a directory for each run, with a file for each content.
 *
 * <p>A file is written under a temporary name, flushed to disk and then renamed, so a crash never
 * leaves part of one under its real name. The file system must support atomic renames. Several
 * processes can share the directory.
 *
 * <p>Directories are named after a hash of the run ID, so an ID can't lead outside the directory,
 * and two IDs that differ only in case stay apart on every file system. Symbolic links inside the
 * directory are refused. Where the file system has POSIX permissions, only the owner can read what
 * this store creates. A directory that already exists keeps its permissions, so make sure that no
 * one else can write to it.
 */
public final class FileContentStore implements ContentStore {

    private final Path directory;
    private final FileAttribute<?>[] privateDirectory;
    private final FileAttribute<?>[] privateFile;

    /**
     * @param directory where to keep the content. It is created if it doesn't exist
     * @throws ContentStoreException if it can't be created
     */
    public FileContentStore(Path directory) {
        boolean posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        this.privateDirectory = permissions(posix, "rwx------");
        this.privateFile = permissions(posix, "rw-------");
        try {
            if (!Files.isDirectory(directory)) {
                createDirectories(directory.toAbsolutePath());
            }
            this.directory = directory.toRealPath();
        } catch (IOException e) {
            throw new ContentStoreException("Cannot create the content directory " + directory, e);
        }
    }

    @Override
    public void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
        try {
            Path runDirectory = runDirectory(run);
            createRunDirectory(runDirectory);
            Path temporary = runDirectory.resolve(ref.id() + "." + UUID.randomUUID() + ".tmp");
            try {
                write(temporary, utf8);
                Files.move(temporary, runDirectory.resolve(ref.id()),
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException e) {
                deleteAfter(e, temporary);
                throw e;
            }
            // The names of the file and of its directory must survive a power cut too.
            flushDirectory(runDirectory);
            flushDirectory(directory);
        } catch (IOException e) {
            throw failure("save content " + ref.id(), run, e);
        }
    }

    @Override
    public Optional<StoredBytes> readBytes(RunId run, ContentRef ref, long offset, int length) {
        try {
            Path runDirectory = runDirectory(run);
            if (!existsAsDirectory(runDirectory)) {
                return Optional.empty();
            }
            try (SeekableByteChannel file = Files.newByteChannel(runDirectory.resolve(ref.id()),
                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = file.size();
                long available = Math.max(0, size - offset);
                ByteBuffer bytes = ByteBuffer.allocate((int) Math.min(length, available));
                file.position(offset);
                while (bytes.hasRemaining() && file.read(bytes) >= 0) {
                    // Reads until the buffer is full or the file ends.
                }
                return Optional.of(new StoredBytes(
                        size, Arrays.copyOf(bytes.array(), bytes.position())));
            }
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw failure("read content " + ref.id(), run, e);
        }
    }

    /** Also deletes temporary files that a crash left behind. */
    @Override
    public void delete(RunId run) {
        try {
            Path runDirectory = runDirectory(run);
            if (!existsAsDirectory(runDirectory)) {
                return;
            }
            try (DirectoryStream<Path> files = Files.newDirectoryStream(runDirectory)) {
                for (Path file : files) {
                    Files.deleteIfExists(file);
                }
            } catch (NoSuchFileException e) {
                return; // Another process deleted it.
            } catch (DirectoryIteratorException e) {
                throw e.getCause();
            }
            Files.deleteIfExists(runDirectory);
            flushDirectory(directory);
        } catch (IOException e) {
            throw failure("delete the content", run, e);
        }
    }

    /** Flushes the parent of each new directory, so that a power cut can't undo it. */
    private void createDirectories(Path path) throws IOException {
        List<Path> parents = new ArrayList<>();
        for (Path p = path; p.getParent() != null && Files.notExists(p); p = p.getParent()) {
            parents.add(p.getParent());
        }
        Files.createDirectories(path, privateDirectory);
        for (Path parent : parents) {
            flushDirectory(parent);
        }
    }

    private Path runDirectory(RunId run) throws IOException {
        return directory.resolve(Utf8.sha256(Utf8.encodeExactly(run.value())));
    }

    private void createRunDirectory(Path runDirectory) throws IOException {
        if (existsAsDirectory(runDirectory)) {
            return;
        }
        try {
            Files.createDirectory(runDirectory, privateDirectory);
        } catch (FileAlreadyExistsException e) {
            existsAsDirectory(runDirectory); // Another thread created it, unless this throws.
        }
    }

    /** @throws NotDirectoryException if something else is there, such as a symbolic link */
    private static boolean existsAsDirectory(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            // Asked once, because another thread can create the directory at any moment.
            attributes = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return false;
        }
        if (!attributes.isDirectory()) {
            throw new NotDirectoryException(path.toString());
        }
        return true;
    }

    private void write(Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(file,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), privateFile)) {
            ByteBuffer remaining = ByteBuffer.wrap(bytes);
            while (remaining.hasRemaining()) {
                channel.write(remaining);
            }
            channel.force(true);
        }
    }

    /** Does nothing where directories can't be opened, as on Windows. */
    private static void flushDirectory(Path directory) throws IOException {
        FileChannel channel;
        try {
            channel = FileChannel.open(directory, StandardOpenOption.READ);
        } catch (IOException e) {
            return;
        }
        try (channel) {
            channel.force(true);
        }
    }

    private static void deleteAfter(Exception failure, Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
    }

    private static FileAttribute<?>[] permissions(boolean posix, String permissions) {
        if (!posix) {
            return new FileAttribute<?>[0];
        }
        return new FileAttribute<?>[] {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))
        };
    }

    private ContentStoreException failure(String action, RunId run, IOException cause) {
        return new ContentStoreException("Cannot " + action + " of run " + run + " in "
                + directory + ": " + cause, cause);
    }
}
