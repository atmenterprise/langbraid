// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps content in memory, up to a total size. When there is too much, the content that was saved
 * or read longest ago is forgotten.
 *
 * <p>Unlike {@link uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore}, this store can't
 * tell which runs are finished, so it can also forget content that an unfinished run needs. Reading
 * it then throws {@link MissingContentException}. Give the store enough space for the runs that are
 * active or paused at the same time, or use a store that keeps everything.
 */
public final class InMemoryContentStore implements ContentStore {

    private static final long DEFAULT_MAX_BYTES = 128L * 1024 * 1024;
    /** Roughly what an entry needs besides its bytes, so that many small ones are limited too. */
    private static final int ENTRY_OVERHEAD = 256;

    private final long maxBytes;
    /** In the order of their last use. */
    private final Map<Key, byte[]> contents = new LinkedHashMap<>(16, 0.75f, true);
    private long usedBytes;

    /** Keeps up to 128 MiB. */
    public InMemoryContentStore() {
        this(DEFAULT_MAX_BYTES);
    }

    /** @param maxBytes the most to keep, counting 256 bytes extra for each content */
    public InMemoryContentStore(long maxBytes) {
        if (maxBytes < 1) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        this.maxBytes = maxBytes;
    }

    /** @throws ContentStoreException if the bytes alone are more than the store may keep */
    @Override
    public synchronized void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
        if (cost(utf8) > maxBytes) {
            throw new ContentStoreException("Cannot save content " + ref.id() + " of run " + run
                    + ": its " + utf8.length + " bytes don't fit in a store limited to "
                    + maxBytes, null);
        }
        Key key = new Key(run, ref.id());
        byte[] replaced = contents.remove(key);
        if (replaced != null) {
            usedBytes -= cost(replaced);
        }
        Iterator<byte[]> oldest = contents.values().iterator();
        while (usedBytes + cost(utf8) > maxBytes) {
            usedBytes -= cost(oldest.next());
            oldest.remove();
        }
        contents.put(key, utf8.clone());
        usedBytes += cost(utf8);
    }

    @Override
    public synchronized Optional<StoredBytes> readBytes(
            RunId run, ContentRef ref, long offset, int length) {
        byte[] content = contents.get(new Key(run, ref.id()));
        if (content == null) {
            return Optional.empty();
        }
        int from = (int) Math.min(offset, content.length);
        int to = (int) Math.min((long) from + length, content.length);
        return Optional.of(new StoredBytes(
                content.length, Arrays.copyOfRange(content, from, to)));
    }

    @Override
    public synchronized void delete(RunId run) {
        Objects.requireNonNull(run, "run");
        contents.entrySet().removeIf(entry -> {
            boolean ofRun = entry.getKey().run().equals(run);
            if (ofRun) {
                usedBytes -= cost(entry.getValue());
            }
            return ofRun;
        });
    }

    private static long cost(byte[] content) {
        return (long) content.length + ENTRY_OVERHEAD;
    }

    private record Key(RunId run, String id) {}
}
