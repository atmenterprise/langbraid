// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

class ContentRefTest {

    private static final String ID = "0123456789abcdef".repeat(2);
    private static final String HASH = "0123456789abcdef".repeat(4);

    /** Journals will hold this, so it must not change. */
    @Test
    void isPlainJson() throws IOException {
        String json = "{\"id\":\"" + ID + "\",\"size\":5,\"sha256\":\"" + HASH + "\"}";
        ContentRef ref = new ContentRef(ID, 5, HASH);
        assertEquals(json, Json.write(ref));
        assertEquals(ref, new ObjectMapper().readValue(json, ContentRef.class));
    }

    @Test
    void refusesAnythingThatCouldBeAPath() {
        for (String id : List.of("", "..", "../" + ID.substring(3), ID + "\n", ID + "0",
                ID.toUpperCase(Locale.ROOT))) {
            assertThrows(IllegalArgumentException.class, () -> new ContentRef(id, 5, HASH));
        }
        assertThrows(IllegalArgumentException.class, () -> new ContentRef(ID, -1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new ContentRef(ID, 5, ID));
    }
}
