// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.content.ChangedContentException;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentSlice;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.MissingContentException;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Tests that any {@link ContentStore} must pass: text comes back exactly as it was saved or not at
 * all, a save can be repeated, and runs can't see or delete each other's content.
 *
 * <pre>{@code
 * class MyContentStoreTest extends ContentStoreContract {
 *     protected ContentStore store() { return new MyContentStore(dataSource); }
 * }
 * }</pre>
 *
 * <p>The store must have space for about 20 MB. That saved content survives a restart depends on
 * the store, so test that separately.
 */
@Timeout(60)
public abstract class ContentStoreContract {

    /** Characters of 1, 2, 3 and 4 bytes. The last is a surrogate pair in Java. */
    private static final String MIXED = "a\u00e9\u20ac\ud83d\ude00";

    /** Returns the store to test. It may be shared between tests: each uses its own runs. */
    protected abstract ContentStore store();

    @Test
    void readsBackExactlyWhatWasSaved() {
        ContentStore store = store();
        RunId run = RunId.random();
        for (String text : List.of("plain", "", "line\r\n\ttab \\ \"quoted\" '", MIXED,
                "NUL \0 inside", "\0", "\ufeffbyte order mark", "e\u0301 is not \u00e9")) {
            ContentRef ref = store.save(run, text);
            assertEquals(text, store.read(run, ref));
            assertEquals(text.getBytes(StandardCharsets.UTF_8).length, ref.size());
        }
    }

    @Test
    void describesTheTextInItsReference() {
        ContentRef ref = store().save(RunId.random(), "abc");
        assertEquals(3, ref.size());
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ref.sha256());
    }

    @Test
    void replacesHalfASurrogatePair() {
        ContentStore store = store();
        RunId run = RunId.random();
        assertEquals("a\ufffdb", store.read(run, store.save(run, "a\ud83db")));
        assertEquals("\ufffd", store.read(run, store.save(run, "\ude00")));
    }

    /** After a crash, a run saves the same text again. */
    @Test
    void savesTheSameTextAgainWithoutHarm() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef first = store.save(run, "text");
        ContentRef other = store.save(run, "other");
        assertEquals(first, store.save(run, "text"));
        assertNotEquals(first.id(), other.id());
        assertEquals("text", store.read(run, first));
        assertEquals("other", store.read(run, other));
    }

    @Test
    void keepsRunsApart() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "secret");
        for (RunId other : List.of(RunId.random(), new RunId(run.value() + " "),
                new RunId(run.value() + "/x"), new RunId(""))) {
            assertThrows(MissingContentException.class, () -> store.read(other, ref));
            assertThrows(MissingContentException.class, () -> store.read(other, ref, 0, 1));
        }
    }

    /** Run IDs are any text, so they must not be used as paths or patterns. */
    @Test
    void acceptsAnyRunId() {
        ContentStore store = store();
        String unique = RunId.random().value();
        List<RunId> runs = new ArrayList<>();
        for (String id : List.of("case-a", "CASE-A", "../up", "/absolute", "a/b", "a\\b", "..", "%",
                "_", "caf\u00e9", "cafe\u0301", "long".repeat(100))) {
            runs.add(new RunId(id + unique));
            runs.add(new RunId(unique + id));
        }
        List<ContentRef> refs = new ArrayList<>();
        for (RunId run : runs) {
            refs.add(store.save(run, "of " + run));
        }
        for (int i = 0; i < runs.size(); i++) {
            assertEquals("of " + runs.get(i), store.read(runs.get(i), refs.get(i)));
            store.delete(runs.get(i));
            for (int j = i + 1; j < runs.size(); j++) {
                assertEquals("of " + runs.get(j), store.read(runs.get(j), refs.get(j)));
            }
        }
    }

    @Test
    void deletesEverythingOfOneRun() {
        ContentStore store = store();
        RunId run = RunId.random();
        RunId other = RunId.random();
        store.delete(run);
        ContentRef first = store.save(run, "same text");
        ContentRef second = store.save(run, "more");
        ContentRef others = store.save(other, "same text");

        store.delete(run);
        store.delete(run);

        assertThrows(MissingContentException.class, () -> store.read(run, first));
        assertThrows(MissingContentException.class, () -> store.read(run, second));
        assertEquals("same text", store.read(other, others));
        assertEquals(first, store.save(run, "same text"));
        assertEquals("same text", store.read(run, first));
    }

    @Test
    void saysThatContentIsMissing() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(RunId.random(), "text");
        store.save(run, "something else");
        assertThrows(MissingContentException.class, () -> store.read(run, ref));
        assertThrows(MissingContentException.class, () -> store.read(run, ref, 0, 10));
        assertThrows(MissingContentException.class, () -> store.read(run, ref, 100, 10));
    }

    @Test
    void saysThatContentHasChanged() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "original");
        for (String changed : List.of("0riginal", "origina", "original+", "")) {
            store.saveBytes(run, ref, changed.getBytes(StandardCharsets.UTF_8));
            assertThrows(ChangedContentException.class, () -> store.read(run, ref));
            if (changed.length() != ref.size()) {
                assertThrows(ChangedContentException.class, () -> store.read(run, ref, 0, 2));
            }
        }
        // Saving the text again repairs it.
        store.save(run, "original");
        assertEquals("original", store.read(run, ref));
    }

    @Test
    void readsPartsWithoutSplittingCharacters() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, MIXED); // Characters start at bytes 0, 1, 3 and 6.
        assertEquals(new ContentSlice("a", 0, 1, 10), store.read(run, ref, 0, 1));
        assertEquals(new ContentSlice("a\u00e9", 0, 3, 10), store.read(run, ref, 0, 2));
        assertEquals(new ContentSlice("\u20ac", 3, 6, 10), store.read(run, ref, 2, 2));
        assertEquals(new ContentSlice("", 6, 6, 10), store.read(run, ref, 4, 2));
        assertEquals(new ContentSlice("\ud83d\ude00", 6, 10, 10), store.read(run, ref, 6, 1));
        assertEquals(new ContentSlice("", 10, 10, 10), store.read(run, ref, 7, 1));
        assertEquals(new ContentSlice(MIXED, 0, 10, 10),
                store.read(run, ref, 0, Integer.MAX_VALUE));
    }

    @Test
    void readsNothingAfterTheEnd() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "abc");
        for (long offset : List.of(3L, 4L, (long) Integer.MAX_VALUE, Long.MAX_VALUE)) {
            ContentSlice slice = store.read(run, ref, offset, 10);
            assertEquals(new ContentSlice("", 3, 3, 3), slice);
            assertFalse(slice.hasMore());
        }
        ContentRef empty = store.save(run, "");
        assertEquals(new ContentSlice("", 0, 0, 0), store.read(run, empty, 0, 10));
    }

    @Test
    void refusesARangeThatMakesNoSense() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "abc");
        assertThrows(IllegalArgumentException.class, () -> store.read(run, ref, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> store.read(run, ref, 0, 0));
    }

    @Test
    void readsEveryCharacterOnceInPartsOfAnySize() {
        ContentStore store = store();
        RunId run = RunId.random();
        String text = MIXED.repeat(5);
        ContentRef ref = store.save(run, text);
        for (int length = 1; length <= 12; length++) {
            assertEquals(text, readInParts(store, run, ref, length));
        }
    }

    @Test
    void keepsLargeTextWhole() {
        ContentStore store = store();
        RunId run = RunId.random();
        String text = (MIXED + "\0 some more text\n").repeat(200_000); // More than 5 MB.
        ContentRef ref = store.save(run, text);
        assertTrue(ref.size() > 5_000_000);
        // Not assertEquals, which would print all of it.
        assertTrue(text.equals(store.read(run, ref)), "the text changed");
        assertTrue(text.equals(readInParts(store, run, ref, 500_000)), "the parts differ");
        store.delete(run);
    }

    /** The bytes returned are the stored ones, whatever the reference says about them. */
    @Test
    void returnsStoredBytesUnchecked() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "abc");
        assertEquals(Optional.empty(), store.readBytes(RunId.random(), ref, 0, 10));
        store.saveBytes(run, ref, new byte[] {5, 0, -1, 7, 8});
        ContentStore.StoredBytes stored = store.readBytes(run, ref, 1, 3).orElseThrow();
        assertEquals(5, stored.totalSize());
        assertEquals(List.of((byte) 0, (byte) -1, (byte) 7), list(stored.bytes()));
        stored = store.readBytes(run, ref, 4, Integer.MAX_VALUE).orElseThrow();
        assertEquals(List.of((byte) 8), list(stored.bytes()));
        stored = store.readBytes(run, ref, 6, 1).orElseThrow();
        assertEquals(5, stored.totalSize());
        assertEquals(List.of(), list(stored.bytes()));
    }

    @Test
    void doesNotKeepTheCallersArray() {
        ContentStore store = store();
        RunId run = RunId.random();
        ContentRef ref = store.save(run, "abc");
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        store.saveBytes(run, ref, bytes);
        bytes[0] = 'x';
        store.readBytes(run, ref, 0, 3).orElseThrow().bytes()[1] = 'x';
        assertEquals("abc", store.read(run, ref));
    }

    /** Two processes can resume the same run, and save the same text at the same time. */
    @Test
    void letsManyThreadsSaveAndReadTheSameText() throws Exception {
        ContentStore store = store();
        RunId run = RunId.random();
        String text = MIXED.repeat(10_000);
        ContentRef ref = store.save(run, text);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String own = "text " + i;
            tasks.add(() -> {
                for (int j = 0; j < 4; j++) {
                    store.save(run, text);
                    store.save(run, own);
                }
                return store.read(run, store.save(run, own)).equals(own);
            });
            tasks.add(() -> {
                for (int j = 0; j < 20; j++) {
                    if (!store.read(run, ref).equals(text)) {
                        return false;
                    }
                }
                return true;
            });
        }
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Boolean> result : threads.invokeAll(tasks)) {
                assertTrue(result.get());
            }
        }
    }

    /** Tools that run in parallel can save the first content of a run at the same time. */
    @Test
    void letsManyThreadsStartTheSameRun() throws Exception {
        ContentStore store = store();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                RunId run = RunId.random();
                List<Callable<String>> tasks = new ArrayList<>();
                for (int j = 0; j < 4; j++) {
                    String text = "text " + j;
                    tasks.add(() -> store.read(run, store.save(run, text)));
                }
                List<Future<String>> results = threads.invokeAll(tasks);
                for (int j = 0; j < results.size(); j++) {
                    assertEquals("text " + j, results.get(j).get());
                }
            }
        }
    }

    private static String readInParts(ContentStore store, RunId run, ContentRef ref, int length) {
        StringBuilder text = new StringBuilder();
        long offset = 0;
        ContentSlice slice;
        do {
            slice = store.read(run, ref, offset, length);
            assertEquals(offset, slice.start());
            assertTrue(slice.end() > offset, "no progress at " + offset);
            assertTrue(slice.end() - slice.start() <= length + 3L, "too much at " + offset);
            text.append(slice.text());
            offset = slice.end();
        } while (slice.hasMore());
        return text.toString();
    }

    private static List<Byte> list(byte[] bytes) {
        List<Byte> list = new ArrayList<>();
        for (byte value : bytes) {
            list.add(value);
        }
        return list;
    }
}
