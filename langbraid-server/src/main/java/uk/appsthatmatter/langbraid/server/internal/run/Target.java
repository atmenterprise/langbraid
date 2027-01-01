// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.server.internal.ApiException;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;

/** An agent or graph that the server runs. */
public sealed interface Target {

    String name();

    /** "agent" or "graph". */
    String kind();

    /**
     * Checks the input a client sent and returns it as JSON text to keep.
     *
     * @throws ApiException if it is not valid input
     */
    String input(JsonNode input);

    RunResult<?> start(String inputJson, RunOptions options);

    RunResult<?> resume(RunId run, List<Decision> decisions, RunOptions options);

    /** Exports the run, or returns null if its store has nothing of it yet. */
    RunRecord record(RunId run);

    /** Where its runs are kept. */
    RunStore store();

    /** Where its runs, and those that they start, save large content. */
    List<ContentStore> contentStores();

    /** Where conversations with it are kept, or null if it can't take part in any. */
    RunStore conversations();

    record AgentTarget(Agent<?> agent) implements Target {

        @Override
        public String name() {
            return agent.name();
        }

        @Override
        public String kind() {
            return "agent";
        }

        @Override
        public String input(JsonNode input) {
            if (input == null || !input.isTextual()) {
                throw ApiException.badRequest("The input of agent " + name() + " is a string");
            }
            return input.toString();
        }

        @Override
        public RunResult<?> start(String inputJson, RunOptions options) {
            return agent.run(ServerJson.read(inputJson).asText(), options);
        }

        @Override
        public RunResult<?> resume(RunId run, List<Decision> decisions, RunOptions options) {
            return agent.resume(run, decisions, options);
        }

        @Override
        public RunRecord record(RunId run) {
            try {
                return agent.runRecord(run);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        @Override
        public RunStore store() {
            return agent.store();
        }

        @Override
        public List<ContentStore> contentStores() {
            return agent.contentStores();
        }

        @Override
        public RunStore conversations() {
            return agent.store();
        }
    }

    record GraphTarget<S extends Record>(Graph<S> graph) implements Target {

        @Override
        public String name() {
            return graph.name();
        }

        @Override
        public String kind() {
            return "graph";
        }

        @Override
        public String input(JsonNode input) {
            if (input == null || !input.isObject()) {
                throw ApiException.badRequest("The input of graph " + name() + " is its state");
            }
            try {
                graph.readState(input.toString());
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            }
            return input.toString();
        }

        @Override
        public RunResult<?> start(String inputJson, RunOptions options) {
            return graph.run(graph.readState(inputJson), options);
        }

        @Override
        public RunResult<?> resume(RunId run, List<Decision> decisions, RunOptions options) {
            return graph.resume(run, decisions, options);
        }

        @Override
        public RunRecord record(RunId run) {
            try {
                return graph.runRecord(run);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        @Override
        public RunStore store() {
            return graph.store();
        }

        @Override
        public List<ContentStore> contentStores() {
            return graph.contentStores();
        }

        @Override
        public RunStore conversations() {
            return null;
        }
    }
}
