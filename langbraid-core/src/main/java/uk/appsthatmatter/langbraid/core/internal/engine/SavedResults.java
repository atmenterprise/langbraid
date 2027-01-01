// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentSlice;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.ContentStoreException;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/**
 * The large tool results that one run may read: its own, and those of the completed turns that it
 * continues from. A conversation's turns all have the same user and tenant, which was checked
 * when the run joined it. A nested run has only its own results.
 */
final class SavedResults {

    private static final Logger LOG = LoggerFactory.getLogger(SavedResults.class);

    /**
     * A result in the content store.
     *
     * @param run the run that saved it
     * @param tool the tool that returned it
     */
    record Saved(RunId run, String tool, ContentRef ref) {}

    private final AgentDefinition<?> agent;
    private final RunId run;
    private final ContextBudget budget;
    /** What the model may read, by content ID. */
    private final Map<String, Saved> readable = new ConcurrentHashMap<>();
    /** The run's own results, by the call that returned them. */
    private final Map<String, Saved> byCall = new ConcurrentHashMap<>();
    /** What was saved or completely read in this segment, so its hash is known to be right. */
    private final Set<Saved> checked = ConcurrentHashMap.newKeySet();
    /** The tools whose results {@code read_result} returned part of, by its call. */
    private final Map<String, String> readFrom = new ConcurrentHashMap<>();

    SavedResults(AgentDefinition<?> agent, RunId run, ContextBudget budget) {
        this.agent = agent;
        this.run = run;
        this.budget = budget;
    }

    /**
     * Checks everything that a run saved, before it resumes.
     *
     * @throws ContentStoreException if something is missing or has changed
     */
    static void check(AgentDefinition<?> agent, RunHistory history) {
        ContentStore store = agent.contentStore();
        if (store == null) {
            // The agent has changed, which the application allowed.
            return;
        }
        for (Saved saved : new HashSet<>(history.savedResults().values())) {
            store.read(saved.run(), saved.ref());
        }
    }

    /** Adds the results of earlier turns, oldest first. They are checked when they are read. */
    void addEarlier(List<Saved> results) {
        for (Saved saved : results) {
            // The same content can also be the run's own, which was checked already.
            readable.merge(saved.ref().id(), saved,
                    (known, other) -> known.run().equals(run) ? known : other);
        }
    }

    /**
     * Adds the results that earlier segments of the run saved.
     *
     * @param areChecked whether {@link #check} has been called
     */
    void addOwn(Map<String, Saved> results, boolean areChecked) {
        results.forEach(this::add);
        if (areChecked) {
            checked.addAll(results.values());
        }
    }

    private void add(String callId, Saved saved) {
        byCall.put(callId, saved);
        readable.put(saved.ref().id(), saved);
    }

    /** The result that a call of this run saved, or null. */
    Saved savedBy(String callId) {
        return byCall.get(callId);
    }

    /**
     * Describes how a tool call ended. A large result is saved first, and only its start and a
     * reference to it are left. What {@code read_result} returns is never saved again.
     */
    JournalEvent.ToolFinished finished(ToolRequest request, ToolOutput output) {
        String callId = request.scope().callId();
        if (request.tool() instanceof ReadResultTool) {
            return new JournalEvent.ToolFinished(callId, output, null, readFrom.get(callId));
        }
        String content = output.content();
        // No character has more than three bytes for each char.
        if (agent.contentStore() == null
                || content.length() <= budget.maxResultBytes() / 3
                || Excerpt.size(content) <= budget.maxResultBytes()) {
            return new JournalEvent.ToolFinished(callId, output);
        }
        String tool = request.call().name();
        Excerpt preview = Excerpt.of(content, budget.previewBytes());
        ContentRef ref;
        try {
            ref = agent.contentStore().save(run, content);
        } catch (ContentStoreException e) {
            // The tool may have had an effect, so the run must go on knowing how it ended.
            LOG.warn("A large result of tool {} in run {} could not be saved, so only its start"
                    + " is kept. The run continues.", tool, run, e);
            return new JournalEvent.ToolFinished(callId, withContent(output,
                    agent.prompts().resultShortened(
                            tool, preview.bytes(), Excerpt.size(content), preview.text())));
        }
        Saved saved = new Saved(run, tool, ref);
        checked.add(saved);
        add(callId, saved);
        return new JournalEvent.ToolFinished(callId, withContent(output,
                agent.prompts().resultSaved(
                        tool, ref.id(), preview.bytes(), ref.size(), preview.text())), ref, null);
    }

    private static ToolOutput withContent(ToolOutput output, String content) {
        return new ToolOutput(content, output.error(), output.sources());
    }

    /**
     * Reads part of a saved result for the model.
     *
     * @throws InvalidJsonException if the arguments are wrong, which the model is told
     * @throws ContentStoreException if the content is missing or has changed
     */
    ToolOutput read(String callId, String argumentsJson) {
        JsonNode arguments = Json.parse(argumentsJson);
        Saved saved = readable.get(arguments.path(ReadResultTool.ID).asText());
        if (saved == null) {
            throw InvalidJsonException.at(ReadResultTool.ID,
                    "is not the id of a result saved in this conversation");
        }
        long size = saved.ref().size();
        long offset = number(arguments, ReadResultTool.OFFSET, 0);
        if (offset < 0 || offset >= size) {
            throw InvalidJsonException.at(ReadResultTool.OFFSET,
                    "must be from 0 to " + (size - 1) + ", because the result has " + size
                            + " bytes");
        }
        long length = number(arguments, ReadResultTool.LENGTH, budget.maxResultBytes());
        if (length < 1) {
            throw InvalidJsonException.at(ReadResultTool.LENGTH, "must be at least 1");
        }
        ContentStore store = agent.contentStore();
        if (!checked.contains(saved)) {
            store.read(saved.run(), saved.ref());
            checked.add(saved);
        }
        readFrom.put(callId, saved.tool());
        ContentSlice part = store.read(saved.run(), saved.ref(), offset,
                (int) Math.min(length, budget.maxResultBytes()));
        return ToolOutput.of(agent.prompts().resultPart(
                part.start(), part.end(), part.size(), part.text()));
    }

    private static long number(JsonNode arguments, String name, long otherwise) {
        JsonNode value = arguments.path(name);
        if (value.isMissingNode()) {
            return otherwise;
        }
        if (!value.canConvertToLong()) {
            throw InvalidJsonException.at(name, "is out of range");
        }
        return value.longValue();
    }
}
