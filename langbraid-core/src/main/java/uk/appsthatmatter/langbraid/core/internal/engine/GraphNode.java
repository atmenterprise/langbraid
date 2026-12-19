// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** Something a graph can do with its state. */
public sealed interface GraphNode<S> {

    String name();

    /** What may happen if the node runs twice with the same state. */
    ToolEffect effect();

    /** A function the application supplies. */
    @FunctionalInterface
    interface StepFunction<S> {
        S apply(S state, ToolContext context) throws Exception;
    }

    record Step<S>(String name, ToolEffect effect, StepFunction<S> function)
            implements GraphNode<S> {

        public Step {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(effect, "effect");
            Objects.requireNonNull(function, "function");
        }
    }

    /**
     * Runs an agent, which is stored as a run called by the graph's run.
     *
     * @param input what the agent is asked, from the state
     * @param output the next state, from the state and the agent's answer
     */
    record AgentCall<S, O>(
            String name,
            AgentDefinition<O> agent,
            Function<S, String> input,
            BiFunction<S, O, S> output)
            implements GraphNode<S> {

        public AgentCall {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(agent, "agent");
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(output, "output");
        }

        @Override
        public ToolEffect effect() {
            return AgentTool.effectOf(agent);
        }

        boolean requiresApproval() {
            return !agent.approvalRequired().isEmpty();
        }
    }

    /**
     * Runs each branch with the same state, then combines their final states.
     *
     * @param join receives the state before the branches and each branch's final state, by the
     *     name of its first node, in the order of {@code branches}
     */
    record Parallel<S>(
            String name, List<String> branches, BiFunction<S, Map<String, S>, S> join)
            implements GraphNode<S> {

        public Parallel {
            Objects.requireNonNull(name, "name");
            branches = List.copyOf(branches);
            Objects.requireNonNull(join, "join");
        }

        /** Combining states has no effect outside the graph. */
        @Override
        public ToolEffect effect() {
            return ToolEffect.READ_ONLY;
        }
    }
}
