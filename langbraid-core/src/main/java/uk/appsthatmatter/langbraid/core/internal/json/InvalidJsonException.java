// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.json;

/** JSON from a model or tool could not be used. The message is safe to show to the model. */
public final class InvalidJsonException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvalidJsonException(String message) {
        super(message);
    }

    /** @param path where the problem is, or empty for the whole value */
    public static InvalidJsonException at(String path, String problem) {
        return new InvalidJsonException(path.isEmpty() ? problem : path + " " + problem);
    }
}
