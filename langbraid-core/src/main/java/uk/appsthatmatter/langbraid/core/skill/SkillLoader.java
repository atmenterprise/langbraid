// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** Reads one skill's folder into memory, without ever leaving the folder. */
final class SkillLoader {

    static final int MAX_SKILL_FILE_BYTES = 256 * 1024;
    static final int MAX_RESOURCE_BYTES = 1024 * 1024;
    static final int MAX_TOTAL_BYTES = 8 * 1024 * 1024;
    static final int MAX_FILES = 500;

    private static final String SKILL_FILE = "SKILL.md";

    /** Has no symbolic links in it. */
    private final Path folder;
    private final String folderName;
    private final SortedMap<String, String> resources = new TreeMap<>();
    private final SortedSet<String> binaries = new TreeSet<>();
    private int files;
    private int totalBytes;

    private SkillLoader(Path folder, String folderName) {
        this.folder = folder;
        this.folderName = folderName;
    }

    static List<Skill> loadAll(Path directory) {
        requireDirectory(directory);
        try {
            Path root = directory.toRealPath();
            List<String> names = visibleNames(root);
            if (hasSkillFile(names, directory.toString())) {
                throw new IllegalArgumentException(directory + " is itself a skill. Read it with"
                        + " Skill.fromDirectory, or pass the directory that holds it.");
            }
            List<Skill> skills = new ArrayList<>();
            for (String name : names) {
                Path folder = root.resolve(name);
                if (!Files.isDirectory(folder)) {
                    continue;
                }
                if (Files.isSymbolicLink(folder)) {
                    throw new IllegalArgumentException(
                            name + " is a symbolic link, which skills can't use");
                }
                List<String> contents;
                try {
                    contents = visibleNames(folder);
                } catch (IOException e) {
                    // A skill has its folder's name, so a folder such as lost+found can't be one.
                    if (!Skill.isValidName(name)) {
                        continue;
                    }
                    throw new UncheckedIOException("Can't read the skill folder " + name, e);
                }
                if (hasSkillFile(contents, name)) {
                    skills.add(new SkillLoader(folder, name).read());
                }
            }
            return skills;
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read the skills in " + directory, e);
        }
    }

    static Skill load(Path directory) {
        requireDirectory(directory);
        try {
            Path given = directory.toAbsolutePath().normalize().getFileName();
            String name = given == null ? "" : given.toString();
            Path folder = directory.toRealPath();
            if (!hasSkillFile(visibleNames(folder), name)) {
                throw new IllegalArgumentException(directory + " has no " + SKILL_FILE);
            }
            return new SkillLoader(folder, name).read();
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read the skill in " + directory, e);
        }
    }

    private static void requireDirectory(Path directory) {
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException(directory + " is not a directory");
        }
    }

    /** Some file systems ignore case and others don't, so a near miss is an error everywhere. */
    private static boolean hasSkillFile(List<String> names, String folderName) {
        if (names.contains(SKILL_FILE)) {
            return true;
        }
        for (String name : names) {
            if (name.equalsIgnoreCase(SKILL_FILE)) {
                throw new IllegalArgumentException(
                        folderName + "/" + name + " must be named " + SKILL_FILE);
            }
        }
        return false;
    }

    private Skill read() throws IOException {
        byte[] bytes = readFile(SKILL_FILE, MAX_SKILL_FILE_BYTES);
        if (bytes.length > MAX_SKILL_FILE_BYTES) {
            throw invalid(SKILL_FILE, "is larger than " + MAX_SKILL_FILE_BYTES + " bytes");
        }
        String text = decode(bytes, true);
        if (text == null) {
            throw invalid(SKILL_FILE, "is not UTF-8 text");
        }
        FrontMatter content = FrontMatter.parse(
                folderName + "/" + SKILL_FILE, Skill.text(SKILL_FILE, text));
        if (content.name() == null) {
            throw invalid(SKILL_FILE, "has no name");
        }
        if (content.description() == null) {
            throw invalid(SKILL_FILE, "has no description");
        }
        readResources("");
        Skill skill;
        try {
            skill = new Skill(content.name(), content.description(), content.body(), List.of(),
                    resources, binaries);
        } catch (IllegalArgumentException e) {
            throw invalid(SKILL_FILE, "is not valid. " + e.getMessage());
        }
        if (!skill.name().equals(folderName)) {
            throw invalid(SKILL_FILE, "has the name " + skill.name()
                    + ", which must match its folder");
        }
        return skill;
    }

    private void readResources(String directory) throws IOException {
        for (String name : visibleNames(folder.resolve(directory))) {
            String path = directory + name;
            if (path.equals(SKILL_FILE)) {
                continue;
            }
            if (++files > MAX_FILES) {
                throw new IllegalArgumentException("Skill folder " + folderName + " has more than "
                        + MAX_FILES + " files and folders");
            }
            if (attributes(path).isDirectory()) {
                readResources(path + "/");
            } else {
                readResource(path);
            }
        }
    }

    private void readResource(String path) throws IOException {
        String checked;
        try {
            checked = Skill.checkPath(path);
        } catch (IllegalArgumentException e) {
            throw invalid(path, "has a name that skills can't use");
        }
        if (resources.containsKey(checked) || binaries.contains(checked)) {
            throw invalid(path, "has the same name as another file");
        }
        byte[] bytes = readFile(path, MAX_RESOURCE_BYTES);
        boolean whole = bytes.length <= MAX_RESOURCE_BYTES;
        String text = decode(bytes, whole);
        if (text == null) {
            binaries.add(checked);
            return;
        }
        if (!whole) {
            throw invalid(path, "is larger than " + MAX_RESOURCE_BYTES + " bytes");
        }
        totalBytes += bytes.length;
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("Skill folder " + folderName + " has more than "
                    + MAX_TOTAL_BYTES + " bytes of text");
        }
        resources.put(checked, Skill.text("resource", text));
    }

    /** Returns one byte more than the limit if the file is larger. */
    private byte[] readFile(String path, int limit) throws IOException {
        // Checked first, because opening a pipe would wait for a writer.
        if (!attributes(path).isRegularFile()) {
            throw invalid(path, "is not a regular file");
        }
        Path file = folder.resolve(path);
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(limit + 1);
        }
        // A folder above the file may have been swapped for a link since it was listed.
        if (!file.toRealPath().startsWith(folder)) {
            throw invalid(path, "is outside the skill's folder");
        }
        return bytes;
    }

    private BasicFileAttributes attributes(String path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(folder.resolve(path),
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) {
            throw invalid(path, "is a symbolic link, which skills can't use");
        }
        return attributes;
    }

    /** Names in a fixed order, without hidden files such as {@code .git} and {@code .DS_Store}. */
    private static List<String> visibleNames(Path directory) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(".")) {
                    names.add(name);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        names.sort(null);
        return names;
    }

    /**
     * Returns null if the bytes are not UTF-8 text.
     *
     * @param whole false if the bytes are only the start of a file, and may end inside a character
     */
    private static String decode(byte[] bytes, boolean whole) {
        CharBuffer text = CharBuffer.allocate(bytes.length);
        if (StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(bytes), text, whole).isError()) {
            return null;
        }
        String decoded = text.flip().toString();
        return decoded.indexOf('\0') < 0 ? decoded : null;
    }

    private IllegalArgumentException invalid(String path, String problem) {
        return new IllegalArgumentException(folderName + "/" + path + " " + problem);
    }
}
