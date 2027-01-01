// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.tool.Tool;

/** Finds the content stores of an agent or graph and of everything it can call. */
public final class ContentStores {

    private final Set<ContentStore> found = Collections.newSetFromMap(new IdentityHashMap<>());

    private ContentStores() {}

    public static List<ContentStore> of(AgentDefinition<?> agent) {
        ContentStores stores = new ContentStores();
        stores.add(agent);
        return List.copyOf(stores.found);
    }

    public static List<ContentStore> of(GraphDefinition<?> graph) {
        ContentStores stores = new ContentStores();
        stores.add(graph);
        return List.copyOf(stores.found);
    }

    private void add(AgentDefinition<?> agent) {
        if (agent.contentStore() != null) {
            found.add(agent.contentStore());
        }
        for (Tool tool : agent.allTools()) {
            switch (tool) {
                case AgentTool<?> called -> add(called.agent());
                case GraphTool<?> called -> add(called.graph());
                default -> { }
            }
        }
    }

    private void add(GraphDefinition<?> graph) {
        graph.nodes().values().forEach(this::add);
    }

    private void add(GraphNode<?> node) {
        switch (node) {
            case GraphNode.AgentCall<?, ?> call -> add(call.agent());
            case GraphNode.Parallel<?> parallel -> { }
            case GraphNode.Step<?> step -> { }
        }
    }
}
