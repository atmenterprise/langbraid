// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;

final class MemoryStores implements Stores {

    @Override
    public String name() {
        return "in memory";
    }

    @Override
    public RunStore create() {
        return new InMemoryRunStore(Integer.MAX_VALUE);
    }

    @Override
    public int appendsPerSample() {
        return 100;
    }

    @Override
    public void settle() {}
}
