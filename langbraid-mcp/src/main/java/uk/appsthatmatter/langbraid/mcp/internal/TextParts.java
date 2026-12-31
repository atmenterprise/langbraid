// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Collects the text of a resource or prompt, and names what isn't text. */
final class TextParts {

    private final List<String> parts = new ArrayList<>();
    private String speaker = "";
    private boolean complete = true;

    /** @param role who says the next part, or null if there is only one speaker */
    void speaker(String role) {
        speaker = role == null ? "" : role.toLowerCase(Locale.ROOT) + ": ";
    }

    void text(String value) {
        parts.add(speaker + value);
    }

    void other(String kind) {
        complete = false;
        parts.add(speaker + "[" + (kind == null ? "other" : kind) + " content]");
    }

    McpConnection.Text joined(String separator) {
        return new McpConnection.Text(String.join(separator, parts), complete);
    }
}
