// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

class JournalCodecTest {

    private static final ProviderData SIGNATURE = new ProviderData("test", "{\"sig\":\"x\"}");

    private static final ContentRef CONTENT =
            new ContentRef("0".repeat(32), 5000, "0".repeat(64));

    static List<JournalEvent> events() {
        Message input = Message.user("Hi");
        ToolSpec tool = new ToolSpec("search", "Search", "{}", ToolEffect.READ_ONLY);
        Part.ToolCall call = new Part.ToolCall("1", "search", "{}", SIGNATURE);
        Message answer = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Text("Hello", SIGNATURE),
                new Part.Reasoning("", SIGNATURE),
                call,
                new Part.Opaque(SIGNATURE)));
        Message results = new Message(
                Message.Role.TOOL, List.of(new Part.ToolResult("1", "search", "none", true)));
        Usage usage = new Usage(10, 2, 3, 4);
        return List.of(
                new JournalEvent.RunStarted(
                        "a", "sha256:0", null, null, "Be brief", List.of(tool), null, 9, input,
                        "ana", "acme", "c", "q"),
                new JournalEvent.MessageAdded(results),
                new JournalEvent.ModelCallStarted("r/1", List.of("r/0"), "test", "m", 1, 4),
                new JournalEvent.SegmentStarted(JournalEvent.SegmentReason.CONTEXT,
                        new JournalEvent.RunOrigin("a", "p", "p/1", "ana", "acme", "c", "q"),
                        "sha256:0", new JournalEvent.Summary("It went well", List.of("search")),
                        List.of(input, answer, results), 0, 0, 7, List.of("r/0"), 8, 5, usage,
                        new JournalEvent.RunCost("USD", new BigDecimal("0.5")),
                        List.of(new JournalEvent.SavedResult("q", "search", CONTENT)),
                        List.of(new TraceRef("trace", "span")), 1.5),
                new JournalEvent.ContextAssembled("r/1", 30, true, 40L,
                        List.of(new JournalEvent.ContextSection("instructions", 30)),
                        List.of(new JournalEvent.ShortenedResult(
                                "1", "search", 5000, 200, CONTENT.id()))),
                new JournalEvent.ModelAttemptStarted("r/1",
                        new ChatRequest("Be brief", List.of(input), List.of(tool), "{}", 9)),
                new JournalEvent.ModelAttemptFailed("r/1", "busy"),
                new JournalEvent.ModelFallback("r/1", "test", "m", "other", "n", "busy"),
                new JournalEvent.ModelCallFinished("r/1",
                        new ChatResponse(answer, StopReason.TOOL_CALLS, usage, "m"),
                        new JournalEvent.ModelCost("other", "n", "USD", new BigDecimal("3"),
                                new BigDecimal("15.5"), new BigDecimal("0.0000345"),
                                new BigDecimal("0.3"), null)),
                new JournalEvent.ToolRequested("r/2", "r/1", call, ToolEffect.READ_ONLY),
                new JournalEvent.ToolStarted("r/2", "{}", "r/2"),
                new JournalEvent.AgentCalled("r/2", "s"),
                new JournalEvent.ToolFinished("r/2", ToolOutput.of("found")
                        .withSources(List.of(new ToolOutput.Source("Doc", "file:doc"))), CONTENT, "other"),
                new JournalEvent.RunFinished(RunStatus.LIMIT_REACHED, null, null,
                        new JournalEvent.LimitUse(Limit.TOKENS, 5, 6), usage,
                        new JournalEvent.RunCost("USD", new BigDecimal("0.000001"))),
                new JournalEvent.DecisionRequested(
                        "r/2", PendingDecision.Reason.APPROVAL_REQUIRED),
                new JournalEvent.RunPaused(usage, null),
                new JournalEvent.RunResumed("sha256:1", new JournalEvent.Definition(
                        "Be briefer", List.of(tool), null, 9)),
                new JournalEvent.DecisionMade(
                        "r/2", Decision.Outcome.ARGUMENTS_REPLACED, "ann", null, "{\"q\":1}"),
                new JournalEvent.TraceRecorded("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331"),
                new JournalEvent.GraphStarted("g", "sha256:2", "p", "p/1", "{\"topic\":\"x\"}",
                        "ana", "acme"),
                new JournalEvent.StepRequested("g/1", "0:write", "write", List.of(),
                        ToolEffect.SIDE_EFFECT, "{\"topic\":\"x\"}"),
                new JournalEvent.StepStarted("g/1", "{\"topic\":\"y\"}"),
                new JournalEvent.StepFinished("g/1", "{\"topic\":\"z\"}", "END", List.of("g/2"),
                        List.of("write", "END")),
                new JournalEvent.StepFailed("g/1", "broken"),
                new JournalEvent.SkillLoaded("r/2",
                        new JournalEvent.LoadedSkill("refunds", "sha256:3")),
                new JournalEvent.ToolsAdded(3, List.of(tool)),
                new JournalEvent.ToolsSelected("r/2", List.of("search")));
    }

    @Test
    void storesWhichCallChoseToolsOnlyIfOneDid() {
        JournalEntry stored = JournalCodec.encode(
                0, Instant.EPOCH, new JournalEvent.ToolsSelected(null, List.of("search")));
        assertEquals("tools_selected", stored.type());
        assertEquals("{\"tools\":[\"search\"]}", stored.dataJson());
        assertEquals(new JournalEvent.ToolsSelected(null, List.of("search")),
                JournalCodec.decode(stored));
    }

    @Test
    void storesAddedToolsAndSkillsOnlyIfThereAreAny() {
        ToolSpec tool = new ToolSpec("search", "Search", "{}", ToolEffect.READ_ONLY);
        JournalEvent.Added added = new JournalEvent.Added(
                List.of(new JournalEvent.LoadedSkill("refunds", "sha256:3")), List.of(tool),
                List.of("send"));
        for (JournalEvent.Added each : Arrays.asList(added, null)) {
            JournalEvent run = new JournalEvent.RunStarted("a", "sha256:0", null, null, "",
                    List.of(), null, 9, Message.user("Hi"), null, null, "c", "q", each);
            JournalEvent segment = new JournalEvent.SegmentStarted(
                    JournalEvent.SegmentReason.TOOLS_ADDED,
                    new JournalEvent.RunOrigin("a", null, null, null, null, null, null),
                    "sha256:0", null, List.of(Message.user("Hi")), 0, 0, 0, List.of(), 1, 1,
                    new Usage(1, 1), null, List.of(), List.of(), 1, each);
            for (JournalEvent event : List.of(run, segment)) {
                JournalEntry stored = JournalCodec.encode(0, Instant.EPOCH, event);
                assertEquals(each != null, stored.dataJson().contains("\"added\""));
                assertEquals(event, JournalCodec.decode(stored));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("events")
    void readsBackWhatItWrote(JournalEvent event) {
        JournalEntry entry = JournalCodec.encode(3, Instant.EPOCH, event);
        assertEquals(event, JournalCodec.decode(entry));
        assertEquals(event instanceof JournalEvent.RunFinished, entry.endsRun());
    }

    @Test
    void coversEveryKindOfEvent() {
        assertEquals(JournalEvent.class.getPermittedSubclasses().length, events().size());
    }

    @Test
    void keepsTimesThatDatabasesCanStore() {
        Instant precise = Instant.parse("2026-12-15T10:00:00.123456789Z");
        JournalEntry entry = JournalCodec.encode(0, precise, events().getFirst());
        assertEquals(Instant.parse("2026-12-15T10:00:00.123456Z"), entry.at());
    }

    @Test
    void readsEntriesWrittenBeforeCostsWereRecorded() {
        JournalEntry paused = new JournalEntry(0, Instant.EPOCH, 1, "run_paused",
                "{\"usage\":{\"inputTokens\":1,\"outputTokens\":2}}");
        assertEquals(new JournalEvent.RunPaused(new Usage(1, 2), null),
                JournalCodec.decode(paused));
    }

    @Test
    void storesNothingAboutTheUserUnlessItIsKnown() {
        JournalEvent run = new JournalEvent.RunStarted("a", "sha256:0", null, null, "", List.of(),
                null, 9, Message.user("Hi"), null, null, null, null);
        JournalEvent graph = new JournalEvent.GraphStarted(
                "g", "sha256:2", null, null, "{}", null, null);

        JournalEntry storedRun = JournalCodec.encode(0, Instant.EPOCH, run);
        JournalEntry storedGraph = JournalCodec.encode(0, Instant.EPOCH, graph);

        // Exactly what 0.1.1 wrote, which had no such fields and still wrote its own nulls.
        assertEquals("{\"graphName\":\"g\",\"fingerprint\":\"sha256:2\",\"parentRunId\":null,"
                + "\"parentCallId\":null,\"stateJson\":\"{}\"}", storedGraph.dataJson());
        assertFalse(storedRun.dataJson().contains("\"user\":"), storedRun.dataJson());
        assertFalse(storedRun.dataJson().contains("\"tenant\":"), storedRun.dataJson());
        assertFalse(storedRun.dataJson().contains("conversation"), storedRun.dataJson());
        assertFalse(storedRun.dataJson().contains("previous"), storedRun.dataJson());
        assertTrue(storedRun.dataJson().contains("\"parentRunId\":null"), storedRun.dataJson());
        assertEquals(run, JournalCodec.decode(storedRun));
        assertEquals(graph, JournalCodec.decode(storedGraph));
    }

    /** Exactly what 0.1.1 wrote, for a run without a conversation. */
    @Test
    void storesNoEarlierMessagesOutsideAConversation() {
        JournalEvent call =
                new JournalEvent.ModelCallStarted("r/1", List.of(), "test", "m", 1, null);
        JournalEntry stored = JournalCodec.encode(0, Instant.EPOCH, call);
        assertEquals("{\"callId\":\"r/1\",\"causedBy\":[],\"provider\":\"test\",\"model\":\"m\","
                + "\"messageCount\":1}", stored.dataJson());
        assertEquals(call, JournalCodec.decode(stored));
    }

    @Test
    void readsBackACallThatSummarises() {
        JournalEvent call = new JournalEvent.ModelCallStarted("r/1", List.of(), "test", "m", 0,
                null, List.of("search"), new JournalEvent.Summarising(new ChatRequest("Summarise",
                        List.of(Message.user("{}")), List.of(), null, 9), List.of("search"), 3,
                        800, 50, 1.25, 1000));
        assertEquals(call, JournalCodec.decode(JournalCodec.encode(0, Instant.EPOCH, call)));
    }

    @Test
    void readsEntriesWrittenBeforeCachedTokensWereCounted() {
        JournalEntry finished = new JournalEntry(0, Instant.EPOCH, 1, "model_call_finished", """
                {"callId":"r/1","response":{"message":{"role":"ASSISTANT","parts":[]},
                "stopReason":"COMPLETE","usage":{"inputTokens":1,"outputTokens":2},"model":"m"},
                "cost":{"provider":"p","model":"m","currency":"USD","inputPerMillionTokens":3,
                "outputPerMillionTokens":15,"amount":0.000033}}""");
        assertEquals(new JournalEvent.ModelCallFinished("r/1",
                        new ChatResponse(new Message(Message.Role.ASSISTANT, List.of()),
                                StopReason.COMPLETE, new Usage(1, 2), "m"),
                        new JournalEvent.ModelCost("p", "m", "USD", new BigDecimal("3"),
                                new BigDecimal("15"), new BigDecimal("0.000033"), null, null)),
                JournalCodec.decode(finished));
    }

    /** 0.1.1 can't read an entry with a field that it doesn't know. */
    @Test
    void storesExactlyWhat011DidWhenNothingNewIsUsed() {
        JournalEvent finished = new JournalEvent.ModelCallFinished("r/1",
                new ChatResponse(new Message(Message.Role.ASSISTANT, List.of()),
                        StopReason.COMPLETE, new Usage(1, 2), "m"),
                new JournalEvent.ModelCost("p", "m", "USD", new BigDecimal("3"),
                        new BigDecimal("15"), new BigDecimal("0.5"), null, null));
        JournalEvent attempt = new JournalEvent.ModelAttemptStarted("r/1",
                new ChatRequest("Be brief", List.of(), List.of(), null, 9));

        assertEquals("{\"callId\":\"r/1\",\"response\":{\"message\":{\"role\":\"ASSISTANT\","
                + "\"parts\":[]},\"stopReason\":\"COMPLETE\",\"usage\":{\"inputTokens\":1,"
                + "\"outputTokens\":2},\"model\":\"m\"},\"cost\":{\"provider\":\"p\",\"model\":\"m\","
                + "\"currency\":\"USD\",\"inputPerMillionTokens\":3,\"outputPerMillionTokens\":15,"
                + "\"amount\":0.5}}", JournalCodec.encode(0, Instant.EPOCH, finished).dataJson());
        assertEquals("{\"callId\":\"r/1\",\"changedRequest\":{\"instructions\":\"Be brief\","
                + "\"messages\":[],\"tools\":[],\"outputSchemaJson\":null,\"maxOutputTokens\":9}}",
                JournalCodec.encode(0, Instant.EPOCH, attempt).dataJson());
    }

    /** Exactly what 0.1.1 wrote, for a result that isn't saved elsewhere. */
    @Test
    void storesNoReferenceForAResultInTheJournal() {
        JournalEvent finished = new JournalEvent.ToolFinished("r/2", ToolOutput.of("found"));
        JournalEntry stored = JournalCodec.encode(0, Instant.EPOCH, finished);
        assertEquals("{\"callId\":\"r/2\",\"output\":{\"content\":\"found\",\"error\":false,"
                + "\"sources\":[]}}", stored.dataJson());
        assertEquals(finished, JournalCodec.decode(stored));
    }

    @Test
    void readsAndWritesToolsAddedToAChangedRequest() {
        JournalEntry old = new JournalEntry(0, Instant.EPOCH, 1, "model_attempt_started", """
                {"callId":"r/1","changedRequest":{"instructions":"Be brief","messages":[],
                "tools":[],"outputSchemaJson":null,"maxOutputTokens":9}}""");
        assertEquals(new JournalEvent.ModelAttemptStarted("r/1",
                        new ChatRequest("Be brief", List.of(), List.of(), null, 9)),
                JournalCodec.decode(old));

        ToolSpec tool = new ToolSpec("search", "Search", "{}", ToolEffect.READ_ONLY);
        JournalEvent added = new JournalEvent.ModelAttemptStarted("r/1",
                new ChatRequest("Be brief", List.of(Message.user("Hi")), List.of(), null, 9,
                        List.of(new ToolAddition(1, List.of(tool)))));
        assertEquals(added, JournalCodec.decode(JournalCodec.encode(0, Instant.EPOCH, added)));
    }

    @Test
    void refusesEntriesFromAnotherVersion() {
        JournalEntry newer = new JournalEntry(0, Instant.EPOCH, 2, "message_added", "{}");
        assertThrows(IllegalArgumentException.class, () -> JournalCodec.decode(newer));
    }
}
