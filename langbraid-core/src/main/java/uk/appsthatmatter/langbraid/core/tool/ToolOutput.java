// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.List;
import java.util.Objects;

/**
 * What a tool returned.
 *
 * @param error whether the tool failed
 * @param sources where the content came from. These are recorded but not sent to the model.
 */
public record ToolOutput(String content, boolean error, List<Source> sources) {

    /** A document or page that the content is based on. */
    public record Source(String title, String uri) {}

    public ToolOutput {
        Objects.requireNonNull(content, "content");
        sources = List.copyOf(sources);
    }

    public static ToolOutput of(String content) {
        return new ToolOutput(content, false, List.of());
    }

    public static ToolOutput error(String content) {
        return new ToolOutput(content, true, List.of());
    }

    public ToolOutput withSources(List<Source> value) {
        return new ToolOutput(content, error, value);
    }
}
