// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

/** A store could not read, save or delete content, for example because its disk is full. */
public class ContentStoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ContentStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
