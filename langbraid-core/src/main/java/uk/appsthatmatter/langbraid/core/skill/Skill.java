// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Instructions for one kind of task, which a model reads only when it needs them, with optional
 * tools and text resources. Make one in code with {@link #of}, or from files with
 * {@link #fromDirectory} or {@link Skills#fromDirectory}.
 *
 * <p>A skill never changes, and holds all of its content in memory. Reading a resource never
 * touches the disk, so what is read always matches {@link #contentHash()}, even if the files have
 * changed since. Nothing in a skill is ever run: a script is only text.
 *
 * <p>In all text, line endings become {@code \n} and a leading byte order mark is removed.
 */
public final class Skill {

    private static final int MAX_NAME = 64;
    private static final int MAX_DESCRIPTION = 1024;
    private static final int MAX_PATH = 512;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");

    private final String name;
    private final String description;
    private final String instructions;
    private final List<Tool> tools;
    private final SortedMap<String, String> resources;
    private final SortedSet<String> binaries;
    private final String contentHash;

    /** @param binaries files that exist but can't be read, because they are not text */
    Skill(
            String name,
            String description,
            String instructions,
            List<Tool> tools,
            SortedMap<String, String> resources,
            SortedSet<String> binaries) {
        this.name = checkName(name);
        this.description = text("description", description).strip();
        this.instructions = text("instructions", instructions);
        if (this.description.isEmpty()) {
            throw new IllegalArgumentException("A skill needs a description");
        }
        if (this.description.codePointCount(0, this.description.length()) > MAX_DESCRIPTION) {
            throw new IllegalArgumentException("A skill's description can have at most "
                    + MAX_DESCRIPTION + " characters");
        }
        if (this.instructions.isBlank()) {
            throw new IllegalArgumentException("A skill needs instructions");
        }
        this.tools = List.copyOf(tools);
        this.resources = resources;
        this.binaries = binaries;
        this.contentHash = hash();
    }

    /**
     * Creates a skill without tools or resources.
     *
     * @param name up to 64 lowercase letters, digits and single hyphens between them
     * @param description when to use the skill, in up to 1,024 characters. The model sees it
     *     before it loads the skill
     * @param instructions what the model reads when it loads the skill
     * @throws IllegalArgumentException if a value is empty, too long or not allowed
     */
    public static Skill of(String name, String description, String instructions) {
        return new Skill(name, description, instructions, List.of(), new TreeMap<>(),
                new TreeSet<>());
    }

    /**
     * Reads one skill from its folder, which holds a {@code SKILL.md}. The folder's name must be
     * the skill's name. The format and limits are those of {@link Skills#fromDirectory}.
     *
     * @throws IllegalArgumentException if the skill is missing or not valid
     * @throws java.io.UncheckedIOException if a file can't be read
     */
    public static Skill fromDirectory(Path folder) {
        return SkillLoader.load(folder);
    }

    /** A copy with more tools. They keep their own effects. */
    public Skill withTools(Tool... added) {
        return withTools(List.of(added));
    }

    /** A copy with more tools. They keep their own effects. */
    public Skill withTools(Collection<? extends Tool> added) {
        List<Tool> all = new ArrayList<>(tools);
        all.addAll(added);
        return new Skill(name, description, instructions, all, resources, binaries);
    }

    /**
     * A copy with one more text resource.
     *
     * @param path a relative path with {@code /} between folders, such as
     *     {@code references/refunds.md}
     * @throws IllegalArgumentException if the path is not allowed or already used
     */
    public Skill withResource(String path, String text) {
        String checked = checkPath(path);
        if (resources.containsKey(checked) || binaries.contains(checked)) {
            throw new IllegalArgumentException(
                    "Skill " + name + " already has a resource at " + checked);
        }
        SortedMap<String, String> all = new TreeMap<>(resources);
        all.put(checked, text("resource", text));
        return new Skill(name, description, instructions, tools, all, binaries);
    }

    public String name() {
        return name;
    }

    /** When to use the skill. */
    public String description() {
        return description;
    }

    public String instructions() {
        return instructions;
    }

    public List<Tool> tools() {
        return tools;
    }

    /** The paths that {@link #readResource} accepts, in alphabetical order. */
    public List<String> resources() {
        return List.copyOf(resources.keySet());
    }

    /**
     * Returns a resource's text. The path may start with {@code ./}.
     *
     * @throws IllegalArgumentException if there is no such text resource. The message can be shown
     *     to a model: it says nothing about where the skill is stored
     */
    public String readResource(String path) {
        Objects.requireNonNull(path, "path");
        String checked = checkPath(path.startsWith("./") ? path.substring(2) : path);
        String text = resources.get(checked);
        if (text != null) {
            return text;
        }
        throw new IllegalArgumentException(binaries.contains(checked)
                ? "This resource of skill " + name + " is not UTF-8 text, so it can't be read"
                : "Skill " + name + " has no resource with this path");
    }

    /**
     * Identifies everything a model could learn from this skill: its name, description,
     * instructions, tool definitions, and the paths and text of its resources. For a file that is
     * not text, only its path counts. The same content has the same hash on every machine.
     */
    public String contentHash() {
        return contentHash;
    }

    /** Leaves out the content, which can be long. */
    @Override
    public String toString() {
        return "Skill[name=" + name + ", tools=" + tools.size() + ", resources="
                + resources.size() + ", contentHash=" + contentHash + "]";
    }

    /** Checks a resource path and returns it in its standard form. */
    static String checkPath(String path) {
        String normal = Normalizer.normalize(path, Normalizer.Form.NFC);
        boolean allowed = normal.length() <= MAX_PATH
                && normal.indexOf('\\') < 0
                && normal.chars().noneMatch(Character::isISOControl)
                && Arrays.stream(normal.split("/", -1)).noneMatch(
                        part -> part.isEmpty() || part.equals(".") || part.equals(".."));
        if (!allowed) {
            throw new IllegalArgumentException("A resource needs a relative path inside the skill,"
                    + " with / between folders, such as references/guide.md");
        }
        return normal;
    }

    /** Puts text in its standard form, so that it doesn't depend on where it was written. */
    static String text(String what, String value) {
        Objects.requireNonNull(value, what);
        if (value.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("A skill's " + what + " must be valid text");
        }
        String text = value.startsWith("\uFEFF") ? value.substring(1) : value;
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    static boolean isValidName(String name) {
        return name.length() <= MAX_NAME && NAME.matcher(name).matches();
    }

    private static String checkName(String name) {
        Objects.requireNonNull(name, "name");
        if (!isValidName(name)) {
            throw new IllegalArgumentException("Invalid skill name. Use up to " + MAX_NAME
                    + " lowercase letters, digits and single hyphens between them.");
        }
        return name;
    }

    private String hash() {
        List<ToolSpec> specs = tools.stream().map(Tool::spec).toList();
        Set<String> toolNames = new HashSet<>();
        for (ToolSpec spec : specs) {
            if (!toolNames.add(spec.name())) {
                throw new IllegalArgumentException(
                        "Skill " + name + " has two tools named " + spec.name());
            }
        }
        String content = Json.write(
                List.of(name, description, instructions, specs, resources, binaries));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }
}
