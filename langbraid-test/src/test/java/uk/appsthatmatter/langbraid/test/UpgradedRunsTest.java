// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;

/** Runs that 0.1.1 stored, finished by agents that now use what 0.1.2 added. */
class UpgradedRunsTest {

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final StoredRuns runs = new StoredRuns(store);
    private final RunId run = StoredRunsFile.read().load("paused", store);

    /** As an Ollama model always does, and others once they are told their window. */
    @Test
    void finishesARunWhoseModelNowHasAContextWindow() {
        Agent<String> filer = runs.filerWith(
                StoredRuns.saveThenAnswer().withContextWindow(100_000)).build();

        RunResult<String> done = filer.resume(run, approval(filer));

        assertEquals("Filed", ((RunResult.Completed<String>) done).output());
        assertEquals(List.of("saved 7"), runs.effects);
        assertTrue(Spec.record(filer, run).at("/operations/2/request/context").isObject());
    }

    @Test
    void finishesARunWhoseAgentNowHasSkillsIfAChangeIsAllowed() {
        Agent<String> filer = runs.filerWith(StoredRuns.saveThenAnswer())
                .skills(Skills.of(Skill.of("filing", "How to file", "File under F."))).build();
        List<Decision> approval = approval(filer);
        assertThrows(ChangedAgentException.class, () -> filer.resume(run, approval));
        assertEquals(List.of(), runs.effects);

        RunResult<String> done = filer.resume(
                run, approval, RunOptions.defaults().allowingChangedAgent());

        assertEquals("Filed", ((RunResult.Completed<String>) done).output());
        assertEquals("agent_changed",
                Spec.record(filer, run).at("/run/segments/0/reason").asText());
    }

    private List<Decision> approval(Agent<String> agent) {
        return StoredRuns.approveAll(agent.resume(run));
    }
}
