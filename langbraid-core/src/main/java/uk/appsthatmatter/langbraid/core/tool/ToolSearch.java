// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.Collection;
import java.util.List;

/**
 * Leaves the choice to the model, which searches with {@value ToolSelector#SEARCH_TOOLS}. See
 * {@link ToolSelector#search(int)}.
 *
 * @param maxResults how many tools and skills one search finds at most
 */
public record ToolSearch(int maxResults) implements ToolSelector {

    public ToolSearch {
        if (maxResults < 1) {
            throw new IllegalArgumentException("A search must be able to find something");
        }
    }

    /** Returns none, because the model chooses. */
    @Override
    public Collection<String> select(ToolSelection selection) {
        return List.of();
    }
}
