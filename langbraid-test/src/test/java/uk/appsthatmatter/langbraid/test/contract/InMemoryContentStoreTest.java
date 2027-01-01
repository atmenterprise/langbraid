// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;

class InMemoryContentStoreTest extends ContentStoreContract {

    private final ContentStore store = new InMemoryContentStore();

    @Override
    protected ContentStore store() {
        return store;
    }
}
