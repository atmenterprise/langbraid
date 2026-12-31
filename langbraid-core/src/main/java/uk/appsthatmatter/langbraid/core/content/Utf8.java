// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** Turns text into bytes and back without hiding damage. */
final class Utf8 {

    /** U+FFFD, the replacement character. */
    private static final byte[] REPLACEMENT = {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD};

    private Utf8() {}

    /** Half a surrogate pair is not a character and has no encoding, so U+FFFD replaces it. */
    static byte[] encode(String text) {
        try {
            return bytes(StandardCharsets.UTF_8.newEncoder()
                    .replaceWith(REPLACEMENT)
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .encode(CharBuffer.wrap(text)));
        } catch (CharacterCodingException e) {
            throw new IllegalStateException("Malformed text is replaced", e);
        }
    }

    /** Like {@link #encode}, but refuses text that would not come back the same. */
    static byte[] encodeExactly(String text) throws CharacterCodingException {
        return bytes(StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text)));
    }

    static String decode(byte[] utf8, int from, int to) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(utf8, from, to - from)).toString();
    }

    /** The first position from {@code index} on where a character starts, or the end. */
    static int nextCharacter(byte[] utf8, int index) {
        int next = Math.min(index, utf8.length);
        while (next < utf8.length && (utf8[next] & 0xC0) == 0x80) {
            next++;
        }
        return next;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }

    private static byte[] bytes(ByteBuffer buffer) {
        return Arrays.copyOfRange(buffer.array(), buffer.arrayOffset() + buffer.position(),
                buffer.arrayOffset() + buffer.limit());
    }
}
