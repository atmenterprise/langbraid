// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * The graph the server tests run: an agent drafts an order, a slow check runs, and {@code send},
 * a side effect, needs approval.
 */
final class Orders {

    record Order(String item, String draft, List<String> notes) {

        Order note(String note) {
            List<String> all = new ArrayList<>(notes);
            all.add(note);
            return new Order(item, draft, all);
        }
    }

    final ScriptedModel model = ScriptedModel.byTurn(text("Two ", "pots ", "of tea"));
    final AtomicInteger sent = new AtomicInteger();
    final Graph<Order> graph;

    Orders(RunStore store, long checkMillis) {
        Agent<String> drafter = Agent.builder("drafter").model(model).store(store).build();
        graph = Graph.builder("orders", Order.class)
                .agent("draft", drafter, order -> "Draft an order for " + order.item(),
                        (order, draft) -> new Order(order.item(), draft, order.notes()))
                .step("check", ToolEffect.READ_ONLY, order -> {
                    sleep(checkMillis);
                    return order.note("checked");
                })
                .step("send", ToolEffect.SIDE_EFFECT, order -> {
                    sent.incrementAndGet();
                    return order.note("sent");
                })
                .start("draft")
                .edge("draft", "check")
                .edge("check", "send")
                .edge("send", Graph.END)
                .requireApproval("send")
                .store(store)
                .build();
    }

    /** How many runs started: each asks the model once. */
    int started() {
        return model.requests().size();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
