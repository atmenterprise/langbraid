// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.net.URI;

/** Shows addresses without the parts that may hold a secret. */
final class Addresses {

    private Addresses() {}

    /** The address without its user information, query and fragment. */
    static String shown(URI uri) {
        String authority = uri.getRawAuthority();
        String path = uri.getRawPath();
        return uri.getScheme() + "://"
                + (authority == null ? "" : authority.substring(authority.lastIndexOf('@') + 1))
                + (path == null ? "" : path);
    }
}
