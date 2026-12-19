// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.interceptor;

import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.run.CallContext;

/**
 * Wraps every attempt to call the model. It can observe the call, change the request or
 * response, answer without calling {@code next}, or throw to block it.
 *
 * <p>Changing earlier messages, instructions or tools can make a provider reject its own
 * reasoning content.
 */
@FunctionalInterface
public interface ModelInterceptor {

    ChatResponse intercept(ChatRequest request, CallContext context, Next next)
            throws ModelException;

    /** The next interceptor, or the model itself. */
    @FunctionalInterface
    interface Next {
        ChatResponse proceed(ChatRequest request) throws ModelException;
    }
}
