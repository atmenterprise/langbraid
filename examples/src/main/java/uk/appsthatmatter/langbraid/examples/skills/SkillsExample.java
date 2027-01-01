// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.skills;

import java.nio.file.Path;
import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * An agent with the skills in {@code examples/skills}, as in docs/guides/skills.md. It loads the
 * one it needs, reads the policy that comes with it, and then has the skill's tool, which waits
 * for approval. Run it from the repository root.
 */
public final class SkillsExample {

    record Refund(String order, int pounds) {}

    private SkillsExample() {}

    public static void main(String[] args) {
        Agent<String> agent =
                support(Models.fromArgsOr(args, scripted()), Path.of("examples", "skills"));

        RunResult<String> result =
                agent.run("Order o-7 arrived broken 10 days ago. I want my 25 pounds back.");
        while (result instanceof RunResult.AwaitingDecision<String> waiting) {
            List<PendingDecision> pending = waiting.pending();
            pending.forEach(call -> System.out.println(
                    "Approving " + call.toolName() + " " + call.argumentsJson()));
            result = agent.resume(waiting.run(),
                    pending.stream().map(call -> call.approve("example")).toList());
        }
        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
        System.out.println(result instanceof RunResult.Completed<String> done
                ? done.output() : result);
    }

    static Agent<String> support(ChatModel model, Path directory) {
        Tool refund = Tools.of("issue_refund", "Pays an order's price back.", Refund.class,
                ToolEffect.SIDE_EFFECT,
                (order, context) -> "Paid back " + order.pounds() + " pounds for " + order.order());
        Skills skills = Skills.fromDirectory(directory).withTools("refunds", refund);
        return Agent.builder("support")
                .model(model)
                .instructions("You answer for a shop.")
                .skills(skills)
                .requireApproval("issue_refund")
                .build();
    }

    /** Like most models, it doesn't accept tools that are added during a conversation. */
    static ScriptedModel scripted() {
        return ScriptedModel.byTurn(
                ScriptedReply.toolCalls(ScriptedReply.toolCall(
                        "1", "load_skill", "{\"name\":\"refunds\"}")),
                ScriptedReply.toolCalls(ScriptedReply.toolCall("2", "load_skill",
                        "{\"name\":\"refunds\",\"resource\":\"references/policy.md\"}")),
                ScriptedReply.toolCalls(ScriptedReply.toolCall(
                        "3", "issue_refund", "{\"order\":\"o-7\",\"pounds\":25}")),
                ScriptedReply.text("I am sorry it arrived broken. Your 25 pounds are on the way."))
                .withCapabilities(ModelInfo.Capability.TOOLS,
                        ModelInfo.Capability.STRUCTURED_OUTPUT);
    }
}
