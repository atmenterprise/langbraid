// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/**
 * The skills that a run has loaded, including those that earlier turns of its conversation did. A
 * skill stays loaded if its content changed. One that the agent doesn't have can't be used, but
 * is remembered, because a later turn can be taken by an agent that has it.
 */
final class LoadedSkills {

    private final Skills available;
    /** By name, so that the order doesn't depend on which of several calls ended first. */
    private final Map<String, JournalEvent.LoadedSkill> loaded = new TreeMap<>();
    /** What calls that haven't finished have read, by call ID. */
    private final Map<String, JournalEvent.LoadedSkill> read = new HashMap<>();

    /** @param available the agent's skills, or null */
    LoadedSkills(Skills available) {
        this.available = available;
    }

    /** Adds the skills that were loaded before. */
    synchronized void restore(Collection<JournalEvent.LoadedSkill> before) {
        for (JournalEvent.LoadedSkill skill : before) {
            loaded.put(skill.name(), skill);
        }
    }

    /** A call read a skill's instructions. It only counts once the model gets them. */
    synchronized void read(String callId, Skill skill) {
        read.put(callId, new JournalEvent.LoadedSkill(skill.name(), skill.contentHash()));
    }

    /** What the call loaded, or null if it loaded nothing or an interceptor refused its result. */
    synchronized JournalEvent.SkillLoaded finished(String callId, ToolOutput output) {
        JournalEvent.LoadedSkill skill = read.remove(callId);
        if (skill == null || output.error()) {
            return null;
        }
        loaded.put(skill.name(), skill);
        return new JournalEvent.SkillLoaded(callId, skill);
    }

    /** All of them, in alphabetical order. */
    synchronized List<JournalEvent.LoadedSkill> all() {
        return List.copyOf(loaded.values());
    }

    /** The names of those that the agent has, in alphabetical order. */
    synchronized List<String> names() {
        return loaded.keySet().stream()
                .filter(name -> available != null && available.find(name).isPresent())
                .toList();
    }
}
