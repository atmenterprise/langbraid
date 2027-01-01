// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.mcp;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;
import uk.appsthatmatter.langbraid.mcp.McpServer;
import uk.appsthatmatter.langbraid.mcp.McpServers;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * Serves an agent over MCP, as in docs/guides/mcp.md, and plays the MCP host with a second agent.
 * The served agent waits for approval, and the host asks its own user before it passes one on.
 *
 * <p>With {@code serve} as the first argument it only serves, so that another host can connect.
 */
public final class McpServerExample {

    record Refund(String order) {}

    private static final Pattern PAUSED = Pattern.compile("Run (\\S+) is paused.*?- call ([^,]+),",
            Pattern.DOTALL);

    private McpServerExample() {}

    public static void main(String[] args) throws InterruptedException {
        boolean serveOnly = args.length > 0 && args[0].equals("serve");
        String[] model = serveOnly ? Arrays.copyOfRange(args, 1, args.length) : args;
        try (McpServer server = serve(
                support(Models.fromArgsOr(model, scriptedSupport())), serveOnly ? 8081 : 0)) {
            System.out.println("Serving on " + server.uri());
            if (serveOnly) {
                Thread.currentThread().join(); // Until the process is stopped.
            }
            System.out.println(askThrough(server, Models.fromArgsOr(model, scriptedHost())));
        }
    }

    static Agent<String> support(ChatModel model) {
        return Agent.builder("support")
                .model(model)
                .instructions("You answer for a shop. Use the tools. Answer in one sentence.")
                .tools(Tools.of("refund", "Refunds an order.", Refund.class,
                        ToolEffect.SIDE_EFFECT, (refund, context) -> {
                            System.out.println("[refunding " + refund.order() + "]");
                            return "Refunded " + refund.order();
                        }))
                .requireApproval("refund")
                .build();
    }

    /** Without an authenticator, it only starts because it is bound to the local machine. */
    static McpServer serve(Agent<String> support, int port) {
        return McpServer.builder()
                .agent(support, "Answers questions about orders, and refunds them.")
                // Lets a host pass decisions on. Its model could then approve calls by itself.
                .acceptDecisions()
                .bind("127.0.0.1", port)
                .start();
    }

    /** The host: an agent that asks a person before each call of continue_run. */
    static String askThrough(McpServer server, ChatModel model) {
        try (McpServers mcp = McpServers.builder()
                .http("shop", server.uri())
                .allow("shop", "support", "continue_run")
                .build()) {
            Agent<String> host = Agent.builder("host")
                    .model(model)
                    .instructions("Pass questions about orders on to support. If it waits for a"
                            + " decision, call continue_run with the decision to approve: the user"
                            + " is asked before that call runs.")
                    .tools(mcp.tools("shop"))
                    .requireApproval("continue_run")
                    .build();
            RunResult<String> result = host.run("Please get me a refund for order o-7.");
            while (result instanceof RunResult.AwaitingDecision<String> waiting) {
                List<PendingDecision> pending = waiting.pending();
                pending.forEach(call -> System.out.println(
                        "The user approves " + call.toolName() + " " + call.argumentsJson()));
                result = host.resume(waiting.run(),
                        pending.stream().map(call -> call.approve("example")).toList());
            }
            return result instanceof RunResult.Completed<String> done
                    ? done.output() : result.toString();
        }
    }

    static ScriptedModel scriptedSupport() {
        return ScriptedModel.byTurn(
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("1", "refund", "{\"order\":\"o-7\"}")),
                ScriptedReply.text("Order o-7 is refunded."));
    }

    static ScriptedModel scriptedHost() {
        return ScriptedModel.byTurn(
                ScriptedReply.toolCalls(ScriptedReply.toolCall(
                        "1", "support", "{\"input\":\"Refund order o-7\"}")),
                // The run and the call are in what support returned.
                (request, onDelta) -> {
                    Matcher paused = PAUSED.matcher(lastResult(request.messages()));
                    if (!paused.find()) {
                        return ScriptedReply.text("Support didn't ask for a decision.")
                                .respond(request, onDelta);
                    }
                    return ScriptedReply.toolCalls(ScriptedReply.toolCall("2", "continue_run",
                            "{\"runId\":\"%s\",\"decisions\":[{\"callId\":\"%s\",\"outcome\":\"approve\"}]}"
                                    .formatted(paused.group(1), paused.group(2))))
                            .respond(request, onDelta);
                },
                (request, onDelta) -> ScriptedReply.text(
                        "Support says: " + lastResult(request.messages()))
                        .respond(request, onDelta));
    }

    private static String lastResult(List<Message> messages) {
        return messages.getLast().parts().stream()
                .filter(Part.ToolResult.class::isInstance)
                .map(part -> ((Part.ToolResult) part).content())
                .findFirst().orElse("");
    }
}
