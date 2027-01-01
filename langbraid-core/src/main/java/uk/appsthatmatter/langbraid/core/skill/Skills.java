// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import uk.appsthatmatter.langbraid.core.tool.Tool;

/** The skills an agent can choose from, each with its own name. Never changes. */
public final class Skills {

    /** The name of the tool that an agent with skills gets, with which the model loads one. */
    public static final String LOAD_SKILL = "load_skill";

    private final SortedMap<String, Skill> byName;

    private Skills(SortedMap<String, Skill> byName) {
        this.byName = Collections.unmodifiableSortedMap(byName);
    }

    /** @throws IllegalArgumentException if two skills have the same name */
    public static Skills of(Skill... skills) {
        return of(List.of(skills));
    }

    /** @throws IllegalArgumentException if two skills have the same name */
    public static Skills of(Collection<Skill> skills) {
        SortedMap<String, Skill> byName = new TreeMap<>();
        for (Skill skill : skills) {
            if (byName.put(skill.name(), skill) != null) {
                throw new IllegalArgumentException("Two skills are named " + skill.name());
            }
        }
        return new Skills(byName);
    }

    /**
     * Reads every skill in a directory. Each skill is a folder with a {@code SKILL.md}:
     *
     * <pre>
     * skills/
     *   refunds/
     *     SKILL.md
     *     references/policy.md
     * </pre>
     *
     * <p>{@code SKILL.md} starts with front matter, followed by the instructions in Markdown:
     *
     * <pre>
     * ---
     * name: refunds
     * description: Decides whether an order can be refunded. Use for any refund question.
     * ---
     * Read references/policy.md first.
     * </pre>
     *
     * <p><b>Front matter</b> is a small part of YAML. Only {@code name}, which must match the
     * folder, and {@code description} are used. Their values can be plain text, which may continue
     * on indented lines; text in single or double quotes on one line; or an indented block after
     * {@code |} or {@code >}. Values are always text, so {@code 42} is not a number. Other keys
     * are ignored, including {@code allowed-tools}. Anything that can't be read for certain is an
     * error.
     *
     * <p><b>Other files</b> in the folder and its subfolders are resources. Files that are not
     * UTF-8 text are left out of {@link Skill#resources()}, and can't be read. Scripts are never
     * run.
     *
     * <p><b>Ignored</b>: names that start with a dot, files beside the skill folders, and folders
     * without a {@code SKILL.md}. If there are no skills, the result is empty.
     *
     * <p><b>Refused</b>: symbolic links to folders and any symbolic links inside a skill, although
     * {@code directory} itself may be one; pipes and other special files; a {@code SKILL.md} over
     * 256 KiB; a text resource over 1 MiB; and a skill with over 8 MiB of text or 500 files and
     * folders. A directory that is itself a skill is also refused: use {@link Skill#fromDirectory}.
     *
     * <p>Everything is read now and kept in memory, so later changes to the files have no effect.
     *
     * @throws IllegalArgumentException if a skill is not valid. The message names the file
     * @throws java.io.UncheckedIOException if a file can't be read
     */
    public static Skills fromDirectory(Path directory) {
        return of(SkillLoader.loadAll(directory));
    }

    /**
     * A copy in which one skill has more tools, for example a skill that was read from files.
     *
     * @throws IllegalArgumentException if there is no such skill
     */
    public Skills withTools(String skillName, Tool... tools) {
        Skill skill = find(skillName).orElseThrow(
                () -> new IllegalArgumentException("There is no skill named " + skillName));
        SortedMap<String, Skill> changed = new TreeMap<>(byName);
        changed.put(skillName, skill.withTools(tools));
        return new Skills(changed);
    }

    /** Every skill, in alphabetical order. */
    public List<Skill> all() {
        return List.copyOf(byName.values());
    }

    public Optional<Skill> find(String name) {
        return Optional.ofNullable(byName.get(Objects.requireNonNull(name, "name")));
    }

    @Override
    public String toString() {
        return "Skills" + byName.keySet();
    }
}
