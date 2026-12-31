// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.FileContentStore;

class FileContentStoreTest extends ContentStoreContract {

    @TempDir
    private Path directory;
    private ContentStore store;

    @BeforeEach
    void createStore() {
        store = new FileContentStore(directory);
    }

    @Override
    protected ContentStore store() {
        return store;
    }
}
