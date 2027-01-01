// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The start of a {@code SKILL.md}. Reads the part of YAML that {@link Skills#fromDirectory}
 * describes, and refuses the rest instead of guessing.
 *
 * @param name null if there is none
 * @param description null if there is none
 * @param body the text after the front matter, without blank lines around it
 */
record FrontMatter(String name, String description, String body) {

    private static final String MARKER = "---";
    private static final Set<String> USED = Set.of("name", "description");
    private static final Set<String> NULLS = Set.of("", "~", "null", "Null", "NULL");

    /**
     * @param file named in errors
     * @param text with {@code \n} line endings
     * @throws IllegalArgumentException if the front matter is missing or can't be read
     */
    static FrontMatter parse(String file, String text) {
        List<String> lines = Arrays.asList(text.split("\n", -1));
        if (!isMarker(lines.get(0))) {
            throw new IllegalArgumentException(
                    file + " must start with front matter, between two lines of " + MARKER);
        }
        int end = 1;
        while (end < lines.size() && !isMarker(lines.get(end))) {
            end++;
        }
        if (end == lines.size()) {
            throw new IllegalArgumentException(
                    file + " has front matter that doesn't end with a line of " + MARKER);
        }
        Map<String, String> values = new Parser(file, lines.subList(0, end)).parse();
        int start = end + 1;
        while (start < lines.size() && lines.get(start).isBlank()) {
            start++;
        }
        String body = String.join("\n", lines.subList(start, lines.size())).stripTrailing();
        return new FrontMatter(values.get("name"), values.get("description"), body);
    }

    private static boolean isMarker(String line) {
        return line.startsWith(MARKER) && line.substring(MARKER.length()).isBlank();
    }

    private static final class Parser {

        private static final Pattern ENTRY = Pattern.compile(
                "([\\p{L}\\p{N}_][^:#\"'\\[\\]{},]*):(?:[ \\t]+(.*))?", Pattern.DOTALL);
        private static final Pattern BLOCK = Pattern.compile("[|>][+-]?(?:[ \\t]+#.*)?",
                Pattern.DOTALL);
        /** What can't start plain text, because YAML gives it another meaning. */
        private static final Pattern RESERVED = Pattern.compile(
                "(?:[\\[\\]{},&*!|>'\"%@`#]|[-?:](?:[ \\t]|$)).*", Pattern.DOTALL);
        private static final Pattern COMMENT = Pattern.compile("(?:^|[ \\t])#");
        private static final Pattern MAPPING = Pattern.compile(":(?:[ \\t]|$)");

        private final String file;
        private final List<String> lines;
        /** The next line to read. The first is the marker. */
        private int next = 1;

        private Parser(String file, List<String> lines) {
            this.file = file;
            this.lines = lines;
        }

        private Map<String, String> parse() {
            Map<String, String> values = new HashMap<>();
            Set<String> seen = new HashSet<>();
            while (next < lines.size()) {
                String line = lines.get(next++);
                if (line.isBlank() || line.strip().startsWith("#")) {
                    continue;
                }
                Matcher entry = ENTRY.matcher(line);
                if (!entry.matches()) {
                    throw problem("expected a line such as 'key: value', without indentation"
                            + " or quotes around the key");
                }
                String key = entry.group(1).strip();
                if (!seen.add(key)) {
                    throw problem(key + " appears twice");
                }
                if (USED.contains(key)) {
                    String value = value(entry.group(2) == null ? "" : entry.group(2).strip());
                    if (value != null) {
                        values.put(key, value);
                    }
                } else {
                    skipValue();
                }
            }
            return values;
        }

        /** Passes over the rest of a value that isn't used, such as a list or a map. */
        private void skipValue() {
            while (next < lines.size()) {
                String line = lines.get(next);
                boolean nested = line.isBlank() || isIndented(line) || line.startsWith("#")
                        || line.equals("-") || line.startsWith("- ");
                if (!nested) {
                    return;
                }
                next++;
            }
        }

        private String value(String start) {
            if (start.startsWith("\"") || start.startsWith("'")) {
                return quoted(start);
            }
            if (start.startsWith("|") || start.startsWith(">")) {
                return block(start);
            }
            return plain(start);
        }

        /** Returns null for a value that YAML reads as null. */
        private String plain(String start) {
            StringBuilder text = new StringBuilder();
            boolean ended = appendPlain(text, start, 0);
            int blankLines = 0;
            while (!ended && next < lines.size()) {
                String line = lines.get(next);
                if (line.isBlank()) {
                    blankLines++;
                } else if (isIndented(line) && !line.strip().startsWith("#")) {
                    next++;
                    ended = appendPlain(text, line.strip(), blankLines);
                    blankLines = 0;
                    continue;
                } else {
                    break;
                }
                next++;
            }
            String value = text.toString();
            return NULLS.contains(value) ? null : value;
        }

        /** Adds one line, and returns whether a comment ended the text. */
        private boolean appendPlain(StringBuilder text, String line, int blankLinesBefore) {
            Matcher comment = COMMENT.matcher(line);
            boolean commented = comment.find();
            String part = commented ? line.substring(0, comment.start()).strip() : line;
            if (part.isEmpty()) {
                return false;
            }
            if (text.isEmpty() && RESERVED.matcher(part).matches()
                    || MAPPING.matcher(part).find()) {
                throw problem("put this text in quotes, or in an indented block after '>',"
                        + " because YAML gives some of its characters another meaning");
            }
            if (!text.isEmpty()) {
                text.append(blankLinesBefore == 0 ? " " : "\n".repeat(blankLinesBefore));
            }
            text.append(part);
            return commented;
        }

        private String quoted(String start) {
            char quote = start.charAt(0);
            StringBuilder text = new StringBuilder();
            int at = 1;
            while (at < start.length()) {
                char c = start.charAt(at++);
                if (c == '\\' && quote == '"') {
                    at = appendEscape(text, start, at);
                } else if (c != quote) {
                    text.append(c);
                } else if (quote == '\'' && at < start.length() && start.charAt(at) == quote) {
                    text.append(quote);
                    at++;
                } else {
                    String rest = start.substring(at);
                    if (!rest.isBlank() && !(isIndented(rest) && rest.strip().startsWith("#"))) {
                        throw problem("there is more text after the closing quote");
                    }
                    return text.toString();
                }
            }
            throw problem("text in quotes must end on the same line. For longer text, use an"
                    + " indented block after '>'");
        }

        /** Adds the character after a backslash, and returns where the text continues. */
        private int appendEscape(StringBuilder text, String source, int at) {
            char escape = at < source.length() ? source.charAt(at) : ' ';
            switch (escape) {
                case '"', '\\', '/' -> text.append(escape);
                case 'n' -> text.append('\n');
                case 'r' -> text.append('\r');
                case 't' -> text.append('\t');
                case 'u' -> {
                    int end = at + 5;
                    String digits = end <= source.length() ? source.substring(at + 1, end) : "";
                    if (!digits.matches("[0-9A-Fa-f]{4}")) {
                        throw problem("\\u needs four hexadecimal digits");
                    }
                    text.append((char) Integer.parseInt(digits, 16));
                    return end;
                }
                default -> throw problem("only \\\", \\\\, \\/, \\n, \\r, \\t and \\u are"
                        + " supported after a backslash. Use single quotes for a plain backslash");
            }
            return at + 1;
        }

        /** Reads an indented block. Line breaks at its end are left out. */
        private String block(String header) {
            if (!BLOCK.matcher(header).matches()) {
                throw problem("only '|' or '>', with an optional '-' or '+', can start a block");
            }
            List<String> block = new ArrayList<>();
            int indent = 0;
            while (next < lines.size()) {
                String line = lines.get(next);
                if (!line.isBlank() && !isIndented(line)) {
                    break;
                }
                next++;
                if (line.isBlank()) {
                    block.add(indent > 0 && line.length() > indent ? line.substring(indent) : "");
                    continue;
                }
                int spaces = 0;
                while (line.charAt(spaces) == ' ') {
                    spaces++;
                }
                if (line.charAt(spaces) == '\t' && (indent == 0 || spaces < indent)) {
                    throw problem("indent with spaces, not tabs");
                }
                if (indent == 0) {
                    indent = spaces;
                } else if (spaces < indent) {
                    throw problem("this line is indented less than the start of its block");
                }
                block.add(line.substring(indent));
            }
            String text = header.startsWith("|") ? String.join("\n", block) : fold(block);
            int end = text.length();
            while (end > 0 && text.charAt(end - 1) == '\n') {
                end--;
            }
            return text.substring(0, end);
        }

        /** Joins lines with spaces, except around blank lines and lines that are indented more. */
        private static String fold(List<String> block) {
            StringBuilder text = new StringBuilder();
            int breaks = 0;
            boolean first = true;
            boolean previousIndented = false;
            for (String line : block) {
                if (line.isEmpty()) {
                    breaks++;
                    continue;
                }
                boolean indented = isIndented(line);
                if (first) {
                    text.append("\n".repeat(breaks));
                } else if (indented || previousIndented) {
                    text.append("\n".repeat(breaks + 1));
                } else {
                    text.append(breaks == 0 ? " " : "\n".repeat(breaks));
                }
                text.append(line);
                first = false;
                previousIndented = indented;
                breaks = 0;
            }
            return text.toString();
        }

        private static boolean isIndented(String line) {
            return line.startsWith(" ") || line.startsWith("\t");
        }

        /** Names the line that was read last. */
        private IllegalArgumentException problem(String problem) {
            return new IllegalArgumentException(file + " line " + next + ": " + problem);
        }
    }
}
