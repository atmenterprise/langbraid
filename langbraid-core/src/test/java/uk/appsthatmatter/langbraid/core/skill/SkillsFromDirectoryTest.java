// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class SkillsFromDirectoryTest {

    private static final String REFUNDS = skillFile("refunds");

    @TempDir
    private Path temp;
    private Path root;

    @BeforeEach
    void createRoot() throws IOException {
        root = Files.createDirectory(temp.resolve("skills"));
    }

    @Test
    void readsSkillsAndTheirResources() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/references/deep/policy.md", "30 days");
        write("refunds/scripts/run.sh", "#!/bin/sh\ntouch ran");
        write("refunds/empty.txt", "");
        write("sales/SKILL.md", skillFile("sales"));

        Skills skills = Skills.fromDirectory(root);

        assertEquals(List.of("refunds", "sales"), skills.all().stream().map(Skill::name).toList());
        Skill refunds = skills.find("refunds").orElseThrow();
        assertEquals("About refunds", refunds.description());
        assertEquals("Do it.", refunds.instructions());
        assertEquals(List.of("empty.txt", "references/deep/policy.md", "scripts/run.sh"),
                refunds.resources());
        assertEquals("30 days", refunds.readResource("references/deep/policy.md"));
        assertEquals("", refunds.readResource("empty.txt"));
    }

    @Test
    void ignoresHiddenFilesAndFoldersThatAreNotSkills() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        String hash = onlySkill().contentHash();
        write(".DS_Store", "x");
        write("README.md", "x");
        write("notes/README.md", "x");
        write(".hidden/SKILL.md", "not valid");
        write("refunds/.DS_Store", "x");
        write("refunds/.env", "KEY=secret");
        write("refunds/.git/config", "x");
        write("refunds/a/.DS_Store", "x");

        assertEquals(hash, onlySkill().contentHash());
        assertEquals(List.of(), onlySkill().resources());
        assertThrows(IllegalArgumentException.class, () -> onlySkill().readResource(".env"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anUnreadableFolderMattersOnlyIfItCouldBeASkill() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        Path system = lock("lost+found");
        Path other = null;
        try {
            assertEquals("refunds", onlySkill().name());
            other = lock("sales");
            String message = assertThrows(UncheckedIOException.class,
                    () -> Skills.fromDirectory(root)).getMessage();
            assertEquals("Can't read the skill folder sales", message);
        } finally {
            unlock(system);
            if (other != null) {
                unlock(other);
            }
        }
    }

    @Test
    void anEmptyDirectoryHasNoSkills() {
        assertEquals(List.of(), Skills.fromDirectory(root).all());
        assertThrows(IllegalArgumentException.class,
                () -> Skills.fromDirectory(root.resolve("missing")));
    }

    @Test
    void readsOneSkillFromItsOwnFolder() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "A");
        Path folder = root.resolve("refunds");

        assertEquals(onlySkill().contentHash(), Skill.fromDirectory(folder).contentHash());
        assertEquals("refunds", Skill.fromDirectory(folder.resolve("../refunds/.")).name());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Skills.fromDirectory(folder))
                .getMessage().contains("Skill.fromDirectory"));
        assertThrows(IllegalArgumentException.class, () -> Skill.fromDirectory(root));
    }

    @Test
    void lineEndingsAndByteOrderMarksMakeNoDifference() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "one\ntwo\n");
        String hash = onlySkill().contentHash();
        write("refunds/SKILL.md", "\uFEFF" + REFUNDS.replace("\n", "\r\n"));
        write("refunds/a.md", "\uFEFFone\r\ntwo\r\n");

        assertEquals(hash, onlySkill().contentHash());
        assertEquals("one\ntwo\n", onlySkill().readResource("a.md"));
    }

    @Test
    void changesAfterLoadingHaveNoEffect() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "before");
        Skill loaded = onlySkill();
        write("refunds/a.md", "after");

        assertEquals("before", loaded.readResource("a.md"));
        assertNotEquals(loaded.contentHash(), onlySkill().contentHash());
        Files.delete(root.resolve("refunds/a.md"));
        assertEquals("before", loaded.readResource("a.md"));
    }

    @Test
    void refusesToReadFilesThatAreNotText() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        String without = onlySkill().contentHash();
        Files.write(root.resolve("refunds/latin.txt"), new byte[] {'a', (byte) 0xE9, 'b'});
        Files.write(root.resolve("refunds/logo.png"), new byte[2 * 1024 * 1024]);

        Skill skill = onlySkill();
        assertEquals(List.of(), skill.resources());
        assertNotEquals(without, skill.contentHash());
        for (String path : List.of("latin.txt", "logo.png")) {
            String message = assertThrows(IllegalArgumentException.class,
                    () -> skill.readResource(path)).getMessage();
            assertTrue(message.contains("not UTF-8 text"), message);
        }
    }

    @Test
    void errorsForTheModelDoNotRevealWhereSkillsAre() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        Files.write(root.resolve("refunds/logo.png"), new byte[1]);
        Skill skill = onlySkill();
        for (String path : List.of("logo.png", "missing", "../x", "/etc/passwd", "C:/x",
                root.resolve("refunds/SKILL.md").toString())) {
            String message = assertThrows(IllegalArgumentException.class,
                    () -> skill.readResource(path)).getMessage();
            assertFalse(message.contains(temp.toString()), message);
        }
    }

    @Test
    void errorsNameTheFile() throws IOException {
        assertInvalid("no front matter", "refunds/SKILL.md must start");
        assertInvalid(skillFile("other"), "refunds/SKILL.md has the name other");
        assertInvalid("---\nname: refunds\n---\nx", "refunds/SKILL.md has no description");
        assertInvalid("---\ndescription: x\n---\nx", "refunds/SKILL.md has no name");
        assertInvalid("---\nname: Refunds\ndescription: x\n---\nx",
                "refunds/SKILL.md is not valid. Invalid skill name");
        assertInvalid("---\nname: refunds\ndescription: ''\n---\nx",
                "refunds/SKILL.md is not valid. A skill needs a description");
        assertInvalid("---\nname: refunds\ndescription: " + "x".repeat(1025) + "\n---\nx",
                "refunds/SKILL.md is not valid. A skill's description");
        assertInvalid("---\nname: refunds\ndescription: x\n---\n",
                "refunds/SKILL.md is not valid. A skill needs instructions");
        assertInvalid("---\nname: refunds\ndescription: a: b\n---\nx", "refunds/SKILL.md line 3");
        assertInvalid(REFUNDS + "\0", "refunds/SKILL.md is not UTF-8 text");
    }

    @Test
    void refusesOtherSpellingsOfTheSkillFile() throws IOException {
        write("refunds/skill.md", REFUNDS);
        assertLoadFails("refunds/skill.md must be named SKILL.md");
    }

    @Test
    void refusesFilesThatAreTooLarge() throws IOException {
        assertInvalid(REFUNDS + "x".repeat(SkillLoader.MAX_SKILL_FILE_BYTES),
                "refunds/SKILL.md is larger");

        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "x".repeat(SkillLoader.MAX_RESOURCE_BYTES));
        assertEquals(List.of("a.md"), onlySkill().resources());
        // The text read, one byte over the limit, ends inside a character.
        write("refunds/a.md", "\u00e9".repeat(SkillLoader.MAX_RESOURCE_BYTES));
        assertLoadFails("refunds/a.md is larger");
    }

    @Test
    void refusesSkillsThatAreTooLarge() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        for (int i = 0; i < 8; i++) {
            write("refunds/" + i, "x".repeat(SkillLoader.MAX_RESOURCE_BYTES));
        }
        assertEquals(8, onlySkill().resources().size());
        write("refunds/more", "x");
        assertLoadFails("refunds has more than " + SkillLoader.MAX_TOTAL_BYTES);
    }

    @Test
    void refusesTooManyFiles() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        for (int i = 1; i < SkillLoader.MAX_FILES; i++) {
            write("refunds/a/" + i, "");
        }
        assertEquals(SkillLoader.MAX_FILES - 1, onlySkill().resources().size());
        write("refunds/a/more", "");
        assertLoadFails("refunds has more than " + SkillLoader.MAX_FILES);
    }

    @Test
    void refusesLinksInsideASkill() throws IOException {
        Path secret = Files.writeString(temp.resolve("secret.txt"), "secret");
        Files.createDirectory(temp.resolve("outside"));
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "A");
        Path link = root.resolve("refunds/link");

        for (Path target : List.of(secret, Path.of("../../secret.txt"), temp.resolve("outside"),
                Path.of("a.md"), temp.resolve("missing"))) {
            Files.createSymbolicLink(link, target);
            assertLoadFails("refunds/link is a symbolic link");
            Files.delete(link);
        }
    }

    @Test
    void refusesALinkedSkillFile() throws IOException {
        Path file = Files.writeString(temp.resolve("other.md"), REFUNDS);
        Files.createDirectory(root.resolve("refunds"));
        Files.createSymbolicLink(root.resolve("refunds/SKILL.md"), file);
        assertLoadFails("refunds/SKILL.md is a symbolic link");
    }

    @Test
    void refusesALinkedSkillFolder() throws IOException {
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(outside.resolve("SKILL.md"), REFUNDS);
        Files.createSymbolicLink(root.resolve("refunds"), outside);
        assertLoadFails("refunds is a symbolic link");
    }

    @Test
    void theApplicationMayPassALink() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/a.md", "A");
        Path link = Files.createSymbolicLink(temp.resolve("link"), root);
        assertEquals(onlySkill().contentHash(),
                Skills.fromDirectory(link).all().get(0).contentHash());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void refusesPipesWithoutWaitingForThem() throws Exception {
        write("refunds/SKILL.md", REFUNDS);
        makePipe(root.resolve("refunds/pipe"));
        assertLoadFails("refunds/pipe is not a regular file");
        Files.delete(root.resolve("refunds/pipe"));
        Files.delete(root.resolve("refunds/SKILL.md"));
        makePipe(root.resolve("refunds/SKILL.md"));
        assertLoadFails("refunds/SKILL.md is not a regular file");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void refusesFileNamesThatOtherSystemsReadAsPaths() throws IOException {
        write("refunds/SKILL.md", REFUNDS);
        write("refunds/b\\a", "x");
        assertLoadFails("has a name that skills can't use");
    }

    @Test
    void skillsCannotStartPrograms() {
        noClasses().should().dependOnClassesThat().belongToAnyOf(
                        ProcessBuilder.class, Runtime.class, ClassLoader.class)
                .check(new ClassFileImporter().importClasses(
                        Skill.class, Skills.class, SkillLoader.class, FrontMatter.class));
    }

    private Skill onlySkill() {
        List<Skill> skills = Skills.fromDirectory(root).all();
        assertEquals(1, skills.size());
        return skills.get(0);
    }

    private void assertInvalid(String skillFile, String problem) throws IOException {
        write("refunds/SKILL.md", skillFile);
        assertLoadFails(problem);
    }

    private void assertLoadFails(String problem) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> Skills.fromDirectory(root)).getMessage();
        assertTrue(message.contains(problem), message);
        assertFalse(message.contains(temp.toString()), message);
    }

    private void write(String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private Path lock(String name) throws IOException {
        Path folder = Files.createDirectory(root.resolve(name));
        Files.setPosixFilePermissions(folder, Set.of());
        assumeFalse(Files.isReadable(folder), "root can read everything");
        return folder;
    }

    private static void unlock(Path folder) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
    }

    private static void makePipe(Path path) throws Exception {
        Process process = new ProcessBuilder("mkfifo", path.toString()).start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
    }

    private static String skillFile(String name) {
        return "---\nname: " + name + "\ndescription: About " + name + "\n---\n\nDo it.\n";
    }
}
