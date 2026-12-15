package uk.appsthatmatter.langbraid.test.contract;

import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;

class InMemoryRunStoreTest extends RunStoreContract {

    private final RunStore store = new InMemoryRunStore();

    @Override
    protected RunStore store() {
        return store;
    }
}
