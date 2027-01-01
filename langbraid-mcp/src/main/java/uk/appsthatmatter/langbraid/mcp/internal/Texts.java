// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

/** Keeps text from servers within bounds. */
public final class Texts {

    private Texts() {}

    /** Returns the text, or its start with a note that says how much there was. */
    public static String shorten(String text, int longest) {
        if (text.length() <= longest) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(longest - 1)) ? longest - 1 : longest;
        return text.substring(0, end) + "\n[Shortened: this is the start of " + text.length()
                + " characters]";
    }
}
