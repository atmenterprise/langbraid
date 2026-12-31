// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.GraphBuilder;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** The limit on how many branches of a graph run at once. */
@Timeout(20)
class ParallelBranchesTest {

    record Sum(int value) {}

    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger most = new AtomicInteger();

    private Sum work(Sum sum) {
        most.accumulateAndGet(running.incrementAndGet(), Math::max);
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            running.decrementAndGet();
        }
        return new Sum(sum.value() + 1);
    }

    /** Three branches, each of which starts three of its own. */
    private GraphBuilder<Sum> nested() {
        GraphBuilder<Sum> graph = Graph.builder("nested", Sum.class)
                .parallel("outer", (before, ends) -> total(ends.values()), "a", "b", "c")
                .start("outer").edge("outer", Graph.END);
        for (String branch : List.of("a", "b", "c")) {
            graph.parallel(branch, (before, ends) -> total(ends.values()),
                            branch + 1, branch + 2, branch + 3)
                    .edge(branch, branch + "end")
                    .step(branch + "end", ToolEffect.READ_ONLY, this::work)
                    .edge(branch + "end", Graph.END);
            for (int i = 1; i <= 3; i++) {
                graph.step(branch + i, ToolEffect.READ_ONLY, this::work)
                        .edge(branch + i, Graph.END);
            }
        }
        return graph;
    }

    private static Sum total(Iterable<Sum> sums) {
        int total = 0;
        for (Sum sum : sums) {
            total += sum.value();
        }
        return new Sum(total);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void nestedBranchesStayWithinTheLimitAndNeverDeadlock(int limit) {
        assertEquals(new Sum(12),
                nested().maxParallelBranches(limit).build().call(new Sum(0)));
        assertEquals(limit, most.get());
    }

    @Test
    void waitingForAPlaceCountsTowardsMaxDuration() {
        CountDownLatch never = new CountDownLatch(1);
        Graph<Sum> graph = Graph.builder("stuck", Sum.class)
                .parallel("both", (before, ends) -> before, "a", "b")
                .step("a", ToolEffect.READ_ONLY, (sum, context) -> {
                    never.await();
                    return sum;
                })
                .step("b", ToolEffect.READ_ONLY, (sum, context) -> {
                    never.await();
                    return sum;
                })
                .start("both").edge("both", Graph.END)
                .edge("a", Graph.END).edge("b", Graph.END)
                .maxParallelBranches(1)
                .limits(Limits.defaults().withMaxDuration(Duration.ofMillis(100)))
                .build();
        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, graph.run(new Sum(0))).limit());
    }

    /** A branch that waits for a person gives up its place. */
    @Test
    void theOtherBranchesRunWhileSomeWaitForAPerson() {
        Graph<Sum> graph = nested().requireApproval("a1", "b1").maxParallelBranches(1).build();

        RunResult<Sum> result = graph.run(new Sum(0));

        List<PendingDecision> pending =
                ((RunResult.AwaitingDecision<Sum>) result).pending();
        assertEquals(2, pending.size());
        result = graph.resume(result.run(),
                pending.stream().map(each -> each.approve("ann")).toList());
        assertEquals(new Sum(12), ((RunResult.Completed<Sum>) result).output());
        assertEquals(1, most.get());
    }

    @Test
    void theLimitMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> nested().maxParallelBranches(0));
    }
}
