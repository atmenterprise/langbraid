// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.run.ConversationId;

/**
 * Who makes a request, as an {@link Authenticator} says. The same user name in two tenants is two
 * callers, and neither can reach what belongs to the other.
 *
 * @param user the user
 * @param tenant the customer or organisation the user belongs to, or null if the application has
 *     none
 */
public record Caller(String user, String tenant) {

    private static final Pattern CONVERSATION =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}");

    public Caller {
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("A caller needs a user");
        }
        if (tenant != null && tenant.isBlank()) {
            throw new IllegalArgumentException("The tenant must not be blank");
        }
    }

    /** A user without a tenant. */
    public Caller(String user) {
        this(user, null);
    }

    /**
     * Whether the run belongs to the caller's tenant, or neither has one. So a run that was
     * started before the application had tenants is out of reach once it has them.
     */
    public boolean sharesTenantOf(RunInfo run) {
        return tenant == null ? run.tenant() == null : tenant.equals(run.tenant());
    }

    /** Whether the caller started the run. */
    public boolean owns(RunInfo run) {
        return sharesTenantOf(run) && user.equals(run.owner());
    }

    /**
     * Where the caller's conversation is stored. Each caller has conversation IDs of their own, as
     * with idempotency keys: two callers who choose the same ID have two conversations, and can't
     * find out about each other's. An application uses this to continue a client's conversation
     * itself, with the same user and tenant. Clients can't decide on, resume or cancel a run that
     * the application starts that way, so the application has to finish it.
     *
     * @param id the ID that the client chose: 1 to 128 letters, digits and {@code . _ ~ : -},
     *     starting with a letter or digit
     * @throws IllegalArgumentException if it is not such an ID
     */
    public ConversationId conversation(String id) {
        if (!CONVERSATION.matcher(id).matches()) {
            throw new IllegalArgumentException("A conversation's ID has 1 to 128 letters, digits"
                    + " and . _ ~ : - and starts with a letter or digit");
        }
        // The tenant's length keeps any two callers apart, whatever their names contain.
        String caller = (tenant == null ? "-" : tenant.length() + ":" + tenant) + "\n" + user;
        return new ConversationId("langbraid-server/" + hash(caller) + "/" + id);
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
