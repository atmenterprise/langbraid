// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import org.a2aproject.sdk.server.TransportMetadata;

/** Tells the A2A SDK, through ServiceLoader, that this process serves the JSON-RPC binding. */
public final class JdkJsonRpcTransport implements TransportMetadata {

    @Override
    public String getTransportProtocol() {
        return "JSONRPC";
    }
}
