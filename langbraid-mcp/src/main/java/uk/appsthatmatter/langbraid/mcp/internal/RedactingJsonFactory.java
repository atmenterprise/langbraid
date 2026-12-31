// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.IOContext;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.MappingJsonFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;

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

        private final Authorization authorization;

        RedactingParser(JsonParser parser, Authorization authorization) {
            super(parser);
            this.authorization = authorization;
        }

        /** Numbers and other literals stay as they are. */
        private String clean(String text) {
            return hasToken(JsonToken.VALUE_STRING) || hasToken(JsonToken.FIELD_NAME)
                    ? authorization.redact(text)
                    : text;
        }

        @Override
        public String currentName() throws IOException {
            return authorization.redact(super.currentName());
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
