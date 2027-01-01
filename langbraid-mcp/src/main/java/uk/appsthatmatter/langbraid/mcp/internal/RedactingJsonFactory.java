// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.IOContext;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.MappingJsonFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.util.Set;

/**
 * Reads JSON with a server's secrets taken out of every string and every field name, so that
 * nothing built from it can hold them.
 */
final class RedactingJsonFactory extends MappingJsonFactory {

    private static final long serialVersionUID = 1L;

    private final transient Authorization authorization;

    RedactingJsonFactory(Authorization authorization) {
        this.authorization = authorization;
    }

    @Override
    protected JsonParser _createParser(InputStream in, IOContext context) throws IOException {
        return new RedactingParser(super._createParser(in, context), authorization);
    }

    @Override
    protected JsonParser _createParser(Reader reader, IOContext context) throws IOException {
        return new RedactingParser(super._createParser(reader, context), authorization);
    }

    @Override
    protected JsonParser _createParser(
            char[] data, int offset, int length, IOContext context, boolean recyclable)
            throws IOException {
        return new RedactingParser(
                super._createParser(data, offset, length, context, recyclable), authorization);
    }

    @Override
    protected JsonParser _createParser(byte[] data, int offset, int length, IOContext context)
            throws IOException {
        return new RedactingParser(
                super._createParser(data, offset, length, context), authorization);
    }

    private static final class RedactingParser extends JsonParserDelegate {

        /** The fields of a JSON-RPC message whose values the client acts on. */
        private static final Set<String> MESSAGE = Set.of("jsonrpc", "id", "method");

        private final Authorization authorization;

        RedactingParser(JsonParser parser, Authorization authorization) {
            super(parser);
            this.authorization = authorization;
        }

        /** Numbers and other literals stay as they are. */
        private String clean(String text) {
            if (hasToken(JsonToken.FIELD_NAME)) {
                return authorization.redactStructure(text);
            }
            if (!hasToken(JsonToken.VALUE_STRING)) {
                return text;
            }
            return isStructure() ? authorization.redactStructure(text) : authorization.redact(text);
        }

        /** The protocol's own values: a message's ID, method and version, and every type. */
        private boolean isStructure() {
            JsonStreamContext at = getParsingContext();
            String name = at.inObject() ? at.getCurrentName() : null;
            return "type".equals(name)
                    || name != null && at.getParent().inRoot() && MESSAGE.contains(name);
        }

        @Override
        public String currentName() throws IOException {
            return authorization.redactStructure(super.currentName());
        }

        @Override
        @Deprecated
        public String getCurrentName() throws IOException {
            return currentName();
        }

        @Override
        public String getText() throws IOException {
            return clean(super.getText());
        }

        @Override
        public int getText(Writer writer) throws IOException {
            String text = getText();
            writer.write(text);
            return text.length();
        }

        @Override
        public boolean hasTextCharacters() {
            return false;
        }

        @Override
        public char[] getTextCharacters() throws IOException {
            return getText().toCharArray();
        }

        @Override
        public int getTextLength() throws IOException {
            return getText().length();
        }

        @Override
        public int getTextOffset() {
            return 0;
        }

        @Override
        public String getValueAsString() throws IOException {
            return clean(super.getValueAsString());
        }

        @Override
        public String getValueAsString(String other) throws IOException {
            return clean(super.getValueAsString(other));
        }
    }
}
