// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

class SkillsExampleTest {

    @Test
    void loadsASkillBeforeItHasItsTool() {
        ScriptedModel model = SkillsExample.scripted();
        Agent<String> agent = SkillsExample.support(model, Path.of("skills"));

        RunResult<String> paused = agent.run("I want my money back.");

        RunResult.AwaitingDecision<String> waiting =
                (RunResult.AwaitingDecision<String>) paused;
        assertEquals("issue_refund", waiting.pending().getFirst().toolName());
        ChatRequest first = model.requests().getFirst();
        assertTrue(first.instructions().contains("- deliveries: Explains"), first.instructions());
        assertFalse(first.instructions().contains("policy.md"), "instructions come later");
        assertEquals(List.of("load_skill"), names(first));
        assertEquals(List.of("load_skill", "issue_refund"), names(model.requests().get(1)));
        assertTrue(model.requests().get(2).messages().toString().contains("Gift cards"));

        assertInstanceOf(RunResult.Completed.class, agent.resume(waiting.run(),
                List.of(waiting.pending().getFirst().approve("test"))));
    }

    private static List<String> names(ChatRequest request) {
        return request.tools().stream().map(ToolSpec::name).toList();
    }
}
