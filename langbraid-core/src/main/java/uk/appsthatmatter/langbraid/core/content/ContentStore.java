// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import java.nio.charset.CharacterCodingException;
import java.util.Objects;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps large text outside the journal. The journal holds only a {@link ContentRef}.
 *
 * <p>Text is saved before the journal entry that refers to it. A crash in between leaves text that
 * nothing refers to, which is harmless: saving the same text again gives the same reference, and
 * {@link #delete} removes everything of the run.
 *
 * <p>Content belongs to one run. The same text saved by two runs is kept twice, so that either run
 * can be deleted, and a reference is of no use to a run that didn't save it.
 *
 * <p>To write a store, implement {@link #saveBytes}, {@link #readBytes} and {@link #delete}. The
 * other methods encode, hash and check the text the same way for every store, so don't override
 * them. Implementations must be safe to use from many threads.
 */
public interface ContentStore {

    /**
     * Saves text for a run. When this returns, the text is stored as safely as the store can.
     *
     * <p>Any text can be saved, including NUL characters. Half a surrogate pair is not a character,
     * so it is saved as U+FFFD.
     *
     * @return the reference to keep in the journal. The same text always gives the same one
     * @throws ContentStoreException if the text can't be saved
     */
    default ContentRef save(RunId run, String text) {
        Objects.requireNonNull(run, "run");
        byte[] utf8 = Utf8.encode(text);
        ContentRef ref = ContentRef.to(utf8);
        saveBytes(run, ref, utf8);
        return ref;
    }

    /**
     * Returns the whole text, after checking its size and SHA-256 hash.
     *
     * @throws MissingContentException if the run has no such content
     * @throws ChangedContentException if it is not what was saved
     * @throws ContentStoreException if the store can't be read
     */
    default String read(RunId run, ContentRef ref) {
        // One byte more than expected is enough to see that the content grew.
        int length = (int) Math.min(ref.size(), Integer.MAX_VALUE - 1) + 1;
        byte[] utf8 = checkedBytes(run, ref, 0, length);
        if (!Utf8.sha256(utf8).equals(ref.sha256())) {
            throw new ChangedContentException(run, ref, "its SHA-256 hash is different");
        }
        try {
            return Utf8.decode(utf8, 0, utf8.length);
        } catch (CharacterCodingException e) {
            throw new ChangedContentException(run, ref, "it is not valid UTF-8");
        }
    }

    /**
     * Returns the characters that start within a range of bytes. A character is a Unicode code
     * point, and is never split: one that starts in the range is returned whole, even if it ends up
     * to 3 bytes after it, and one that started before the range is left out. So reading on from
     * {@link ContentSlice#end} returns every character once, and always makes progress.
     *
     * <p>Only the size of the whole text is checked, and that this part is valid UTF-8. Checking
     * the hash would mean reading everything, so a change that keeps the size can go unnoticed. Use
     * {@link #read(RunId, ContentRef)} where that matters, such as when a run resumes.
     *
     * @param offset the first byte of the range. From the end of the text on, the slice is empty
     * @param length how many bytes the range has, at least 1
     * @throws MissingContentException if the run has no such content
     * @throws ChangedContentException if it is seen not to be what was saved
     * @throws ContentStoreException if the store can't be read
     */
    default ContentSlice read(RunId run, ContentRef ref, long offset, int length) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }
        if (length < 1) {
            throw new IllegalArgumentException("length must be positive");
        }
        long from = Math.min(offset, ref.size());
        // The last character can have 3 more bytes.
        byte[] utf8 = checkedBytes(run, ref, from, (int) Math.min(length + 3L, Integer.MAX_VALUE));
        int start = from == 0 ? 0 : Utf8.nextCharacter(utf8, 0);
        int end = Utf8.nextCharacter(utf8, length);
        try {
            if (start > 3) {
                throw new CharacterCodingException(); // No character has so many more bytes.
            }
            String text = Utf8.decode(utf8, start, end);
            return new ContentSlice(text, from + start, from + end, ref.size());
        } catch (CharacterCodingException e) {
            throw new ChangedContentException(run, ref, "it is not valid UTF-8");
        }
    }

    /**
     * Deletes everything saved for a run. Does nothing if there is nothing, so it can be repeated
     * after a crash. The runs that it started have their own content, which is kept.
     *
     * <p>A run's content must be kept for as long as the run can be resumed or read, and must not
     * be deleted while the run is running.
     *
     * @throws ContentStoreException if something could not be deleted
     */
    void delete(RunId run);

    /**
     * Stores bytes for a run under {@link ContentRef#id}, replacing any that are there. For
     * {@link #save} to call: applications don't need it.
     *
     * <p>Readers must see all of the bytes or none, even after a crash. When this returns, the
     * bytes must be as durable as the store promises.
     *
     * @param utf8 must not be changed, or kept without copying it
     * @throws ContentStoreException if the bytes can't be stored
     */
    void saveBytes(RunId run, ContentRef ref, byte[] utf8);

    /**
     * Returns stored bytes without checking them, or empty if this run has nothing under
     * {@link ContentRef#id}. For the {@code read} methods to call: applications don't need it.
     *
     * <p>Only the ID may be used to find the bytes. The size and hash in the reference say what
     * should be there, not what is.
     *
     * @param offset the first byte to return, at least 0. It can be past the end
     * @param length the most bytes to return, at least 1. Less is returned only at the end. It can
     *     be far more than there is, so don't allocate this much
     * @throws ContentStoreException if the store can't be read
     */
    Optional<StoredBytes> readBytes(RunId run, ContentRef ref, long offset, int length);

    /**
     * What a store holds under an ID.
     *
     * @param totalSize the size of everything stored under the ID, not only of {@code bytes}
     * @param bytes the part asked for
     */
    record StoredBytes(long totalSize, byte[] bytes) {}

    private byte[] checkedBytes(RunId run, ContentRef ref, long offset, int length) {
        Objects.requireNonNull(run, "run");
        StoredBytes stored = readBytes(run, ref, offset, length)
                .orElseThrow(() -> new MissingContentException(run, ref));
        if (stored.totalSize() != ref.size()) {
            throw new ChangedContentException(run, ref,
                    "it has " + stored.totalSize() + " bytes, not " + ref.size());
        }
        long expected = Math.min(length, ref.size() - offset);
        if (stored.bytes().length != expected) {
            throw new ChangedContentException(run, ref, "the store returned "
                    + stored.bytes().length + " bytes instead of " + expected);
        }
        return stored.bytes();
    }
}
