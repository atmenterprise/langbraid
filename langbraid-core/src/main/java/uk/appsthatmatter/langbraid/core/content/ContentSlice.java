// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

/**
 * Part of a stored text. Positions count the bytes of the text in UTF-8, starting at 0.
 *
 * @param text whole characters only
 * @param start where {@code text} starts
 * @param end where {@code text} ends, which is where to read on from
 * @param size the size of the whole text
 */
public record ContentSlice(String text, long start, long end, long size) {

    /** Whether there is more text after this. */
    public boolean hasMore() {
        return end < size;
    }
}
