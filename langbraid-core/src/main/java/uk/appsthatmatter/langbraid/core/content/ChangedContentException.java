// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import uk.appsthatmatter.langbraid.core.run.RunId;

/** Stored content is not what was saved: its size, hash or encoding is wrong. */
public class ChangedContentException extends ContentStoreException {

    private static final long serialVersionUID = 1L;

    /** @param reason what is wrong, without any of the content */
    public ChangedContentException(RunId run, ContentRef ref, String reason) {
        super("Content " + ref.id() + " of run " + run + " has changed since it was saved: "
                + reason, null);
    }
}
