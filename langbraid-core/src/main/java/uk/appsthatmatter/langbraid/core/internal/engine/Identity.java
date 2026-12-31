// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;

/**
 * Who a run works for. A run keeps the identity it started with, whoever resumes it.
 *
 * @param user the user, or null
 * @param tenant the user's customer or organisation, or null
 */
public record Identity(String user, String tenant) {

    static Identity of(JournalEvent.RunStarted started) {
        return new Identity(started.user(), started.tenant());
    }

    static Identity of(JournalEvent.GraphStarted started) {
        return new Identity(started.user(), started.tenant());
    }
}
