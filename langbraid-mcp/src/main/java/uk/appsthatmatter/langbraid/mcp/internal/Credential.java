// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.BiFunction;
import uk.appsthatmatter.langbraid.core.run.RunContext;

/** What one run logs in to a server with. */
public final class Credential {

    private final String identity;
    private final BiFunction<HttpClient, Duration, Authorization> opener;

    private Credential(
            String identity, BiFunction<HttpClient, Duration, Authorization> opener) {
        this.identity = identity;
        this.opener = opener;
    }

    /** A fixed header, or none. */
    public static Credential of(Authorization authorization) {
        return new Credential(authorization.isPresent() ? "header:" + authorization.value() : "",
                (http, timeout) -> authorization);
    }

    public static Credential of(OAuthSettings settings) {
        return new Credential("oauth:" + settings.identity(),
                (http, timeout) -> Authorization.of(new AccessTokens(settings, http, timeout)));
    }

    /** The secret itself, to tell credentials apart. Only a keyed hash of it may be kept. */
    String identity() {
        return identity;
    }

    Authorization open(HttpClient http, Duration timeout) {
        return opener.apply(http, timeout);
    }

    @Override
    public String toString() {
        return "[redacted]";
    }

    /** Works out the credential for a server. */
    public interface Source {

        /**
         * @param run the run that needs it, or null if there is none
         * @throws IllegalStateException if there is no credential for the run
         */
        Credential of(RunContext run);

        /** Whether runs can have different credentials. */
        boolean perRun();
    }
}
