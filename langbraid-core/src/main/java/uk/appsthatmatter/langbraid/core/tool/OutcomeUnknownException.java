// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

/**
 * Thrown by a tool, or a step of a graph, that doesn't know whether its call took effect, for
 * example because the connection was lost before the answer arrived.
 *
 * <p>If it is a {@link ToolEffect#SIDE_EFFECT}, the run pauses and a person decides whether the
 * call runs again, as when the run stopped during the call. Interceptors can't retry it or hide
 * that. For other effects this is an ordinary failure.
 *
 * <p>The message goes to observers and interceptors, and for other effects to the model, so it
 * must not hold secrets.
 */
public class OutcomeUnknownException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public OutcomeUnknownException(String message, Throwable cause) {
        super(message, cause);
    }
}
