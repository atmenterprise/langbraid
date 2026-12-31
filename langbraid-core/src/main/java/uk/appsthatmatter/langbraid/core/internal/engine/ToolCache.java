// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;

/** The latest results of one tool, kept apart by user and tenant. */
final class ToolCache {

    /** @param arguments the arguments in a form that is the same for equal JSON */
    private record Key(String tenant, String user, String arguments) {}

    private record Saved(ToolOutput output, long savedAt) {}

    private final long maxAge;
    private final LongSupplier nanos;
    /** The least recently used first. */
    private final Map<Key, Saved> entries;

    ToolCache(ToolPolicy.Cache settings, LongSupplier nanos) {
        this.maxAge = Nanos.of(settings.maxAge());
        this.nanos = nanos;
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {

            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Saved> eldest) {
                return size() > settings.maxEntries();
            }
        };
    }

    /** Returns the result, or null if there is none that this run may use. */
    ToolOutput find(String argumentsJson, RunContext context) {
        Key key = key(argumentsJson, context);
        if (key == null) {
            return null;
        }
        synchronized (entries) {
            Saved entry = entries.get(key);
            if (entry == null) {
                return null;
            }
            if (nanos.getAsLong() - entry.savedAt() >= maxAge) {
                entries.remove(key);
                return null;
            }
            return entry.output();
        }
    }

    void put(String argumentsJson, RunContext context, ToolOutput output) {
        Key key = key(argumentsJson, context);
        if (key == null) {
            return;
        }
        synchronized (entries) {
            entries.put(key, new Saved(output, nanos.getAsLong()));
        }
    }

    /** Null if it isn't known who the run works for, so that nobody gets another's result. */
    private static Key key(String argumentsJson, RunContext context) {
        return context.user() == null || context.tenant() == null
                ? null
                : new Key(context.tenant(), context.user(), Json.canonical(argumentsJson));
    }
}
