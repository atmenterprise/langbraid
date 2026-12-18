// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.message;

import java.util.Objects;

/** A typed piece of a message. Any part a model produces can carry {@link ProviderData}. */
public sealed interface Part {

    /** Provider content to send back unchanged, or null if there is none. */
    default ProviderData providerData() {
        return null;
    }

    record Text(String text, ProviderData providerData) implements Part {
        public Text(String text) {
            this(text, null);
        }
    }

    /** A readable account of the model's reasoning. The text can be empty. */
    record Reasoning(String text, ProviderData providerData) implements Part {}

    record ToolCall(String id, String name, String argumentsJson, ProviderData providerData)
            implements Part {
        public ToolCall {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(argumentsJson, "argumentsJson");
        }
    }

    record ToolResult(String callId, String toolName, String content, boolean error)
            implements Part {}

    /** Content with no provider-neutral meaning. */
    record Opaque(ProviderData providerData) implements Part {
        public Opaque {
            Objects.requireNonNull(providerData, "providerData");
        }
    }
}
