// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

/** Thrown by a tool to fail the whole run instead of reporting an error to the model. */
public class FatalToolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public FatalToolException(String message, Throwable cause) {
        super(message, cause);
    }
}
