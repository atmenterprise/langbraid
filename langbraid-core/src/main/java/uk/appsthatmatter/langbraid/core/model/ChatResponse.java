// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** A complete model response. {@code model} is the model that actually answered. */
public record ChatResponse(Message message, StopReason stopReason, Usage usage, String model) {}
