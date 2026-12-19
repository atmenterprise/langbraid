// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.Objects;

/** What the model is told about a tool, and how safe the tool is to repeat. */
public record ToolSpec(
        String name, String description, String inputSchemaJson, ToolEffect effect) {

    public ToolSpec {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(inputSchemaJson, "inputSchemaJson");
        Objects.requireNonNull(effect, "effect");
    }
}
