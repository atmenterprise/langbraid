// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.core.event.RunEvent;

/** A question worth reasoning about, and a way to print the streamed answer. */
final class Puzzle {

    static final String QUESTION = "A bat and a ball cost 1.10 in total. The bat costs 1.00"
            + " more than the ball. How much does the ball cost? Answer in one sentence.";

    private Puzzle() {}

    /** Prints reasoning dimmed, then the answer. */
    static void print(RunEvent event) {
        switch (event) {
            case RunEvent.ReasoningDelta reasoning ->
                    System.out.print("\u001B[2m" + reasoning.text() + "\u001B[0m");
            case RunEvent.TextDelta text -> System.out.print(text.text());
            case RunEvent.MessageCompleted done -> System.out.println();
            default -> { }
        }
    }
}
