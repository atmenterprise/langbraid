// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

/**
 * The start of a text.
 *
 * @param text whole characters only
 * @param bytes the size of {@code text} in UTF-8, as a content store counts it
 */
record Excerpt(String text, long bytes) {

    /** Takes as many characters as fit in this many bytes of UTF-8. */
    static Excerpt of(String text, long maxBytes) {
        long bytes = 0;
        int end = 0;
        while (end < text.length()) {
            int character = text.codePointAt(end);
            int size = size(character);
            if (bytes + size > maxBytes) {
                break;
            }
            bytes += size;
            end += Character.charCount(character);
        }
        return new Excerpt(text.substring(0, end), bytes);
    }

    /** The size of a text in UTF-8. */
    static long size(String text) {
        long bytes = 0;
        for (int i = 0; i < text.length(); ) {
            int character = text.codePointAt(i);
            bytes += size(character);
            i += Character.charCount(character);
        }
        return bytes;
    }

    /** Half a surrogate pair is stored as U+FFFD, which has three bytes like it. */
    private static int size(int character) {
        if (character < 0x80) {
            return 1;
        }
        if (character < 0x800) {
            return 2;
        }
        return character < 0x10000 ? 3 : 4;
    }
}
