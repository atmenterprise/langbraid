// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.prompt;

import java.time.Duration;
import java.util.Collection;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;

/**
 * Every piece of text the framework itself can send to a model. Override a method to change its
 * text, and pass the result to the agent builder.
 */
public interface Prompts {

    /** The text used unless an agent supplies its own. */
    Prompts DEFAULTS = new Prompts() { };

    /** Names the tool that collects typed output from models without structured output. */
    default String outputToolName() {
        return "submit_answer";
    }

    default String outputToolDescription() {
        return "Submit the final answer. Call this once, after all other tools have finished.";
    }

    /** Sent when the output tool is called together with other tools. */
    default String outputToolNotAlone() {
        return "Not accepted. Read the other tool results first, then submit the final answer.";
    }

    /**
     * Sent in a conversation's later turns, as the result of the output tool's call in an
     * earlier one.
     */
    default String outputAccepted() {
        return "Accepted.";
    }

    default String invalidOutput(String problem) {
        return "The answer does not match the required format: " + problem
                + ". Reply again with the corrected answer only.";
    }

    /** Sent when the model answers with text that is not valid, instead of the output tool. */
    default String outputToolNotCalled() {
        return "Submit the final answer by calling " + outputToolName() + ".";
    }

    default String unknownTool(String name, Collection<String> available) {
        return "There is no tool named " + name + ". Available tools: "
                + String.join(", ", available);
    }

    default String invalidArguments(String problem) {
        return "Invalid arguments: " + problem;
    }

    /** Must not include stack traces, or anything else the model shouldn't see. */
    default String toolFailed(String toolName, Exception failure) {
        return toolName + " failed: " + failure.getMessage();
    }

    /** Sent when a tool that is safe to repeat runs for longer than its timeout. */
    default String toolTimedOut(String toolName, Duration timeout) {
        return toolName + " did not finish within " + timeout.toMillis() + " ms and was stopped,"
                + " so it may or may not have taken effect";
    }

    /** Describes the tool that reads more of a result that was too large to send in full. */
    default String readResultDescription() {
        return "Reads part of a tool result that was too large to show in full. Give the id that"
                + " came with the result. offset is the first byte to read, and 0 if left out."
                + " length is how many bytes to read at most. The answer says where to continue.";
    }

    /**
     * Sent instead of a tool result that was saved because it is large. It must give the ID, or
     * the model can't read the rest.
     *
     * @param shownBytes the size of {@code preview}, which is where to continue reading
     */
    default String resultSaved(
            String toolName, String id, long shownBytes, long totalBytes, String preview) {
        return "This result of " + toolName + " is too large to show in full. It was saved with"
                + " id " + id + " and has " + totalBytes + " bytes. The first " + shownBytes
                + " follow. To read more, call " + ContextPolicy.READ_RESULT + " with this id and"
                + " offset " + shownBytes + ".\n\n" + preview;
    }

    /** Sent as part of a saved result, from byte {@code start} up to but not including {@code end}. */
    default String resultPart(long start, long end, long totalBytes, String text) {
        return "Bytes " + start + " to " + end + " of " + totalBytes + "."
                + (end < totalBytes ? " Continue from offset " + end + "." : " This is the end.")
                + "\n\n" + text;
    }

    /** Sent instead of a tool result that doesn't fit, when the rest of it can't be read. */
    default String resultShortened(
            String toolName, long shownBytes, long totalBytes, String preview) {
        return "This result of " + toolName + " is too large to show in full. Only the first "
                + shownBytes + " of " + totalBytes + " bytes follow, and the rest was left out."
                + "\n\n" + preview;
    }

    /** Sent instead of calling a tool that has failed too many times in a row. */
    default String toolUnavailable(String toolName) {
        return toolName + " was not called, because it has failed several times in a row."
                + " Continue without it, or try again later.";
    }

    /** Sent when an agent called as a tool stops without an answer. */
    default String agentStopped(String agentName, String reason) {
        return agentName + " stopped without an answer: " + reason;
    }

    /** Sent when a person rejects a tool call. */
    default String toolRejected(String toolName, String reason) {
        return "A person rejected this call to " + toolName + ": " + reason;
    }

    /**
     * Sent when a tool was interrupted, and a person decided not to run it again. Its effect may
     * or may not have happened.
     */
    default String toolNotRepeated(String toolName, String reason) {
        return toolName + " was interrupted and was not run again, so it may or may not have"
                + " taken effect: " + reason;
    }
}
