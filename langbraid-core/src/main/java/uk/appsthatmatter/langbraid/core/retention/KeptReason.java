// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.retention;

/** Why {@link Retention} kept a run or conversation. More reasons may be added. */
public enum KeptReason {

    /** The store has no such run or conversation. It may have been deleted before. */
    UNKNOWN,

    /**
     * The run, or the conversation's latest turn, is running, paused or interrupted, or a run that
     * it started may still be running.
     */
    NOT_FINISHED,

    /**
     * Another run started it, and goes with it. That run is kept: it hasn't finished, or it
     * finished too recently.
     */
    STARTED_BY_RUN,

    /**
     * It is a turn of a conversation, which is only deleted as a whole. The conversation is kept:
     * its latest turn hasn't finished, or it was used too recently.
     */
    IN_CONVERSATION,

    /**
     * It saved content, and {@link Retention#withContent} named no store to delete it from.
     * Nothing could find that content once the run is gone.
     */
    HAS_CONTENT,

    /** The journal is not that of a run, so this is not the right way to delete it. */
    NOT_A_RUN,

    /** The journal is damaged, or a later version of LangBraid wrote it. */
    UNREADABLE
}
