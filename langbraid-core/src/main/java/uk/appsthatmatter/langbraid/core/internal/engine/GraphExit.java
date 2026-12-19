// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Where a graph goes after a node. */
public sealed interface GraphExit<S> {

    /** Every node this exit can lead to. */
    List<String> targets();

    /** Always goes to the same node. */
    record Edge<S>(String to) implements GraphExit<S> {

        public Edge {
            Objects.requireNonNull(to, "to");
        }

        @Override
        public List<String> targets() {
            return List.of(to);
        }
    }

    /** Chooses one of the declared targets from the node's new state. */
    record Route<S>(Function<S, String> choose, List<String> targets) implements GraphExit<S> {

        public Route {
            Objects.requireNonNull(choose, "choose");
            targets = List.copyOf(targets);
        }
    }
}
