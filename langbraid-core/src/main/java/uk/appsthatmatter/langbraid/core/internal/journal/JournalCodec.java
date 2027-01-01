// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Converts between journal events and stored entries. */
public final class JournalCodec {

    private static final int FORMAT_VERSION = 1;
    private static final String SEGMENT_STARTED = "segment_started";

    /** The stored names. They must not change, even if the records are renamed. */
    private static final Map<String, Class<? extends JournalEvent>> TYPES = Map.ofEntries(
            Map.entry("run_started", JournalEvent.RunStarted.class),
            Map.entry("message_added", JournalEvent.MessageAdded.class),
            Map.entry("model_call_started", JournalEvent.ModelCallStarted.class),
            Map.entry("context_assembled", JournalEvent.ContextAssembled.class),
            Map.entry("model_attempt_started", JournalEvent.ModelAttemptStarted.class),
            Map.entry("model_attempt_failed", JournalEvent.ModelAttemptFailed.class),
            Map.entry("model_fallback", JournalEvent.ModelFallback.class),
            Map.entry("model_call_finished", JournalEvent.ModelCallFinished.class),
            Map.entry("tool_requested", JournalEvent.ToolRequested.class),
            Map.entry("tool_started", JournalEvent.ToolStarted.class),
            Map.entry(SEGMENT_STARTED, JournalEvent.SegmentStarted.class),
            Map.entry("agent_called", JournalEvent.AgentCalled.class),
            Map.entry("tool_finished", JournalEvent.ToolFinished.class),
            Map.entry("skill_loaded", JournalEvent.SkillLoaded.class),
            Map.entry("tools_added", JournalEvent.ToolsAdded.class),
            Map.entry("tools_selected", JournalEvent.ToolsSelected.class),
            Map.entry("run_finished", JournalEvent.RunFinished.class),
            Map.entry("decision_requested", JournalEvent.DecisionRequested.class),
            Map.entry("run_paused", JournalEvent.RunPaused.class),
            Map.entry("run_resumed", JournalEvent.RunResumed.class),
            Map.entry("decision_made", JournalEvent.DecisionMade.class),
            Map.entry("trace_recorded", JournalEvent.TraceRecorded.class),
            Map.entry("graph_started", JournalEvent.GraphStarted.class),
            Map.entry("step_requested", JournalEvent.StepRequested.class),
            Map.entry("step_started", JournalEvent.StepStarted.class),
            Map.entry("step_finished", JournalEvent.StepFinished.class),
            Map.entry("step_failed", JournalEvent.StepFailed.class));

    private static final Map<Class<?>, String> NAMES = TYPES.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getValue, Map.Entry::getKey));

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .addMixIn(Part.class, PartTypes.class)
            .addMixIn(Usage.class, UsageFields.class)
            .addMixIn(ChatRequest.class, ChatRequestFields.class)
            .build();

    /** Adds type names to message parts without annotating the public API. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Part.Text.class, name = "text"),
        @JsonSubTypes.Type(value = Part.Reasoning.class, name = "reasoning"),
        @JsonSubTypes.Type(value = Part.ToolCall.class, name = "tool_call"),
        @JsonSubTypes.Type(value = Part.ToolResult.class, name = "tool_result"),
        @JsonSubTypes.Type(value = Part.Opaque.class, name = "opaque")
    })
    private interface PartTypes {}

    /**
     * Leaves out what 0.1.1 didn't write unless it is used, because 0.1.1 can't read an entry
     * with a field it doesn't know.
     */
    private interface UsageFields {

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        long cacheReadInputTokens();

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        long cacheWriteInputTokens();
    }

    /** Like {@link UsageFields}. */
    private interface ChatRequestFields {

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<ToolAddition> toolAdditions();
    }

    private JournalCodec() {}

    public static JournalEntry encode(long sequence, Instant at, JournalEvent event) {
        try {
            // Microseconds, so that databases can store the time without changing it.
            return new JournalEntry(sequence, at.truncatedTo(ChronoUnit.MICROS), FORMAT_VERSION,
                    NAMES.get(event.getClass()), MAPPER.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write " + event.getClass(), e);
        }
    }

    /**
     * Reads what is needed to continue a run: everything from its latest segment on, or the whole
     * journal if it has none. The entries keep their sequence numbers. Runs that the run called
     * before that are only listed in the whole journal.
     */
    public static List<JournalEntry> readLatestSegment(RunStore store, RunId run) {
        List<JournalEntry> segment = store.readFromLast(run, SEGMENT_STARTED);
        return segment.isEmpty() ? store.read(run) : segment;
    }

    public static JournalEvent decode(JournalEntry entry) {
        Class<? extends JournalEvent> type = TYPES.get(entry.type());
        if (type == null || entry.formatVersion() != FORMAT_VERSION) {
            throw new IllegalArgumentException("Cannot read journal entry " + entry.type()
                    + " version " + entry.formatVersion());
        }
        try {
            return MAPPER.readValue(entry.dataJson(), type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Journal entry is damaged: " + entry.type(), e);
        }
    }
}
