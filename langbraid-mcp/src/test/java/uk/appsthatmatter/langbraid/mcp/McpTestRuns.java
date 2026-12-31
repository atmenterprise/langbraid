// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;

/** Contexts of runs for tests that call tools without an agent. */
final class McpTestRuns {

    private record Call(RunId runId, String agentName, Cancellation cancellation, String tenant,
            String user) implements ToolContext {

        @Override
        public String callId() {
            return "call";
        }

        @Override
        public String idempotencyKey() {
            return "call";
        }
    }

    private McpTestRuns() {}

    static ToolContext run(String tenant) {
        return run(tenant, null);
    }

    static ToolContext run(String tenant, String user) {
        return run(tenant, user, "test");
    }

    static ToolContext run(String tenant, String user, String agent) {
        return new Call(RunId.random(), agent, new Cancellation(), tenant, user);
    }

    static void eventually(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), what);
    }
}
