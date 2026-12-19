// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.graph;

import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.examples.support.Models;

/**
 * The graph in docs/guides/graphs.md: two branches gather notes at the same time, an agent
 * writes a draft, a check sends it back until it is short enough, and publishing waits for
 * approval. Prints the graph before it runs, and again with the run drawn on top.
 */
public final class GraphExample {

    /** The graph's state. Each step returns a new one. */
    record Article(String topic, List<String> notes, String draft, int drafts, boolean published) {

        Article(String topic) {
            this(topic, List.of(), "", 0, false);
        }

        Article withNote(String note) {
            List<String> more = new ArrayList<>(notes);
            more.add(note);
            return new Article(topic, more, draft, drafts, published);
        }

        Article withDraft(String text) {
            return new Article(topic, notes, text, drafts + 1, published);
        }

        String brief() {
            return "Write three sentences about " + topic + ". Use these notes: " + notes
                    + (draft.isEmpty() ? "" : ". Your last draft was too long: " + draft);
        }

        boolean shortEnough() {
            return draft.length() <= 600;
        }
    }

    private GraphExample() {}

    public static void main(String[] args) {
        Graph<Article> graph = graph(Models.fromArgs(args));
        System.out.println(graph.toMermaid());

        RunResult<Article> result = graph.run(new Article("checking archived files"),
                GraphExample::show);
        while (result instanceof RunResult.AwaitingDecision<Article> waiting) {
            List<Decision> decisions = new ArrayList<>();
            for (PendingDecision pending : waiting.pending()) {
                System.out.printf("%nApproving %s%n", pending.toolName());
                decisions.add(pending.approve("example"));
            }
            result = graph.resume(waiting.run(), decisions);
        }
        System.out.printf("%n%s%n", graph.toMermaid(graph.runRecord(result.run())));
        System.out.println(RunTimeline.render(graph.runRecord(result.run())));
    }

    static Graph<Article> graph(ChatModel model) {
        Agent<String> writer = Agent.builder("writer")
                .model(model)
                .instructions("You write short, plain articles.")
                .build();
        return Graph.builder("article", Article.class)
                .parallel("research", (before, branches) -> {
                    Article joined = before;
                    for (Article branch : branches.values()) {
                        joined = joined.withNote(branch.notes().getLast());
                    }
                    return joined;
                }, "policy", "history")
                .step("policy", ToolEffect.READ_ONLY,
                        article -> article.withNote("Policy: check each archive once a year."))
                .step("history", ToolEffect.READ_ONLY,
                        article -> article.withNote("Last year 2 of 40 archives were damaged."))
                .agent("write", writer, Article::brief, Article::withDraft)
                .step("publish", ToolEffect.SIDE_EFFECT, article -> {
                    System.out.printf("%nPublished:%n%s%n", article.draft());
                    return new Article(article.topic(), article.notes(), article.draft(),
                            article.drafts(), true);
                })
                .start("research")
                .edge("policy", Graph.END)
                .edge("history", Graph.END)
                .edge("research", "write")
                .route("write", article -> article.shortEnough() || article.drafts() >= 3
                        ? "publish" : "write", "write", "publish")
                .edge("publish", Graph.END)
                .requireApproval("publish")
                .maxSteps(10)
                .build();
    }

    private static void show(RunEvent event) {
        switch (event) {
            case RunEvent.StepStarted step -> System.out.printf("[%s]%n", step.node());
            case RunEvent.StepFinished step ->
                    System.out.printf("[%s -> %s]%n", step.node(), step.next());
            default -> { }
        }
    }
}
