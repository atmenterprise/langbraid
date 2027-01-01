// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/** What the tests of {@link McpServer} offer. New ones on the same store stand for a restart. */
final class ServedAgents {

    record Refund(String order) {}

    record Order(String item, int price) {}

    /** The refunds that took effect, with the user the run works for. */
    static final class Refunds extends CopyOnWriteArrayList<String> {
        private static final long serialVersionUID = 1L;
    }

    final ScriptedModel model = ScriptedModel.byTurn(
            toolCalls(toolCall("c1", "refund", "{\"order\":\"o-7\"}")), text("Refunded o-7"));
    final CountDownLatch release = new CountDownLatch(1);
    /** Asks before it refunds. */
    final Agent<String> support;
    /** Answers at once. */
    final Agent<String> greeter;
    /** Answers once released. */
    final Agent<String> slow;
    final Agent<String> broken;
    final Agent<String> limited;
    final Graph<Order> pricing;

    ServedAgents(RunStore store, List<String> refunds) {
        support = Agent.builder("support").model(model).store(store)
                .tools(Tools.of("refund", "Refunds an order", Refund.class,
                        ToolEffect.SIDE_EFFECT, (refund, context) -> {
                            refunds.add(refund.order() + " for " + context.user());
                            return "done";
                        }))
                .requireApproval("refund")
                .build();
        greeter = agent("greeter", store, text("Hello"));
        slow = agent("slow", store, (request, onDelta) -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelException("interrupted", false, e);
            }
            return text("Finally").respond(request, onDelta);
        });
        broken = agent("broken", store, (request, onDelta) -> {
            throw new IllegalStateException("password=hunter2-secret");
        });
        limited = Agent.builder("limited").model(ScriptedModel.byTurn(
                        toolCalls(toolCall("c1", "look", "{\"order\":\"o-7\"}")), text("Never")))
                .store(store)
                .tools(Tools.of("look", "Looks", Refund.class, ToolEffect.READ_ONLY,
                        (refund, context) -> "seen"))
                .limits(Limits.defaults().withMaxModelCalls(1))
                .build();
        pricing = Graph.builder("pricing", Order.class)
                .step("price", ToolEffect.READ_ONLY, order -> new Order(order.item(), 5))
                .start("price")
                .edge("price", Graph.END)
                .store(store)
                .build();
    }

    McpServer.Builder offered() {
        return McpServer.of(support).agent(greeter, "Says hello").agent(slow).agent(broken)
                .agent(limited).graph(pricing, "Prices an order").bind("127.0.0.1", 0);
    }

    private static Agent<String> agent(String name, RunStore store, ScriptedReply reply) {
        return Agent.builder(name).model(ScriptedModel.byTurn(reply)).store(store).build();
    }
}
