// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

/** Partial output from a model call. New kinds may be added, so always handle unknown ones. */
public interface ChatDelta {

    record Text(String text) implements ChatDelta {}

    record Reasoning(String text) implements ChatDelta {}
}
