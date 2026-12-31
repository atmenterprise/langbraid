// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import uk.appsthatmatter.langbraid.core.run.RunId;

/** A run's store no longer has the content that a reference points to, or never had it. */
public class MissingContentException extends ContentStoreException {

    private static final long serialVersionUID = 1L;

    public MissingContentException(RunId run, ContentRef ref) {
        super("Content " + ref.id() + " of run " + run + " is missing. It was deleted, dropped by"
                + " a store with limited space, or saved in another store", null);
    }
}
