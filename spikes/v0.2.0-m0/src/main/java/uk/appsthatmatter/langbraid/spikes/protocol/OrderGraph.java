// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import java.util.concurrent.atomic.AtomicInteger;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * The graph both prototypes serve: an agent drafts an order, a slow check runs, and sending it
 * needs approval. The check gives a client time to lose its connection mid-run.
 */
final class OrderGraph {

    record Order(String request, String draft, String sentTo) {}

    /** How many times the send step really ran, across every run. */
    static final AtomicInteger SENT = new AtomicInteger();

    private OrderGraph() {}

    static Graph<Order> build(RunStore store) {
        Agent<String> writer = Agent.builder("writer")
                .model(ScriptedModel.byTurn(
                        text("Dear Leeds team, ", "please send ", "40 blue lamps ", "by Friday.")))
                .instructions("Write a short order.")
                .store(store)
                .build();
        return Graph.builder("order", Order.class)
                .agent("draft", writer, Order::request,
                        (order, draft) -> new Order(order.request(), draft, order.sentTo()))
                .step("check", ToolEffect.READ_ONLY, order -> {
                    sleep(600);
                    return order;
                })
                .step("send", ToolEffect.SIDE_EFFECT, order -> {
                    SENT.incrementAndGet();
                    return new Order(order.request(), order.draft(), "supplier@example.com");
                })
                .start("draft")
                .edge("draft", "check")
                .edge("check", "send")
                .edge("send", Graph.END)
                .requireApproval("send")
                .store(store)
                .build();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
