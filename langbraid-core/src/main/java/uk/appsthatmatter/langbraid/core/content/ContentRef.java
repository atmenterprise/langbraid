// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Refers to text in a {@link ContentStore}. A journal keeps this instead of the text. It is only
 * valid together with the run that saved the text.
 *
 * @param id 32 hexadecimal digits in lower case, so it is safe in file names
 * @param size the number of bytes the text has in UTF-8
 * @param sha256 the SHA-256 hash of those bytes: 64 hexadecimal digits in lower case
 */
public record ContentRef(String id, long size, String sha256) {

    private static final int ID_LENGTH = 32;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{" + ID_LENGTH + "}");
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");

    /** @throws IllegalArgumentException if a value doesn't have the form described above */
    public ContentRef {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sha256, "sha256");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("A content ID must be 32 hexadecimal digits");
        }
        if (size < 0) {
            throw new IllegalArgumentException("size must not be negative");
        }
        if (!SHA_256.matcher(sha256).matches()) {
            throw new IllegalArgumentException("sha256 must be 64 hexadecimal digits");
        }
    }

    /** The ID comes from the hash, so saving the same text again gives the same reference. */
    static ContentRef to(byte[] utf8) {
        String sha256 = Utf8.sha256(utf8);
        return new ContentRef(sha256.substring(0, ID_LENGTH), utf8.length, sha256);
    }
}
