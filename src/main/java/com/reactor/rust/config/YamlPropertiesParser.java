package com.reactor.rust.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Zero-dependency, reflection-free YAML-to-flat-properties parser supporting nested maps,
 * lists (indexed and comma-joined), quoted scalars, comments, and Spring-style multi-document
 * {@code ---} profile blocks ({@code spring.config.activate.on-profile} / {@code reactor.config.on-profile}).
 */
public final class YamlPropertiesParser {
    private YamlPropertiesParser() {}

    public static Properties parse(InputStream input, Set<String> activeProfiles) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return parseLines(lines, activeProfiles == null ? Set.of() : activeProfiles);
    }

    public static Properties parse(String yamlContent, Set<String> activeProfiles) {
        List<String> lines = yamlContent == null ? List.of() : List.of(yamlContent.split("\\R"));
        return parseLines(lines, activeProfiles == null ? Set.of() : activeProfiles);
    }

    private static Properties parseLines(List<String> lines, Set<String> activeProfiles) {
        List<List<String>> documents = splitDocuments(lines);
        Properties merged = new Properties();
        for (List<String> doc : documents) {
            Map<String, String> flat = parseSingleDocument(doc);
            String requiredProfile = flat.get("reactor.config.on-profile");
            if (requiredProfile == null || requiredProfile.isBlank()) {
                requiredProfile = flat.get("spring.config.activate.on-profile");
            }
            if (requiredProfile != null && !requiredProfile.isBlank()) {
                if (!matchesAnyProfile(requiredProfile, activeProfiles)) {
                    continue;
                }
            }
            for (Map.Entry<String, String> entry : flat.entrySet()) {
                String key = entry.getKey();
                if (!"spring.config.activate.on-profile".equals(key)
                        && !"reactor.config.on-profile".equals(key)) {
                    merged.setProperty(key, entry.getValue());
                }
            }
        }
        return merged;
    }

    private static boolean matchesAnyProfile(String expr, Set<String> active) {
        for (String token : expr.split("[,|]")) {
            String trimmed = token.trim();
            if (trimmed.startsWith("!")) {
                if (!active.contains(trimmed.substring(1).trim())) return true;
            } else if (active.contains(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static List<List<String>> splitDocuments(List<String> lines) {
        List<List<String>> docs = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if ("---".equals(trimmed)) {
                if (!current.isEmpty()) {
                    docs.add(current);
                    current = new ArrayList<>();
                }
            } else if ("...".equals(trimmed)) {
                if (!current.isEmpty()) {
                    docs.add(current);
                    current = new ArrayList<>();
                }
            } else {
                current.add(line);
            }
        }
        if (!current.isEmpty()) docs.add(current);
        return docs;
    }

    private record Scope(int indent, String key) {}

    private static Map<String, String> parseSingleDocument(List<String> lines) {
        Map<String, String> out = new LinkedHashMap<>();
        Deque<Scope> stack = new ArrayDeque<>();
        Map<String, Integer> listCounters = new LinkedHashMap<>();

        for (String rawLine : lines) {
            String cleaned = stripComment(rawLine);
            if (cleaned.isBlank()) continue;
            int indent = countLeadingSpaces(cleaned);
            String trimmed = cleaned.trim();

            if (trimmed.startsWith("- ")) {
                while (!stack.isEmpty() && stack.peek().indent() > indent) {
                    stack.pop();
                }
                String prefix = currentPrefix(stack);
                int idx = listCounters.merge(prefix, 0, (old, one) -> old + 1);
                String itemVal = unquote(trimmed.substring(2).trim());
                if (!prefix.isEmpty()) {
                    out.put(prefix + "[" + idx + "]", itemVal);
                    // Also maintain comma-joined value for convenient list property binding
                    out.merge(prefix, itemVal, (a, b) -> a + "," + b);
                }
                continue;
            }

            int colon = findKeyColon(trimmed);
            if (colon <= 0) continue;

            while (!stack.isEmpty() && stack.peek().indent() >= indent) {
                stack.pop();
            }

            String key = unquote(trimmed.substring(0, colon).trim());
            String rest = trimmed.substring(colon + 1).trim();
            if (rest.isEmpty()) {
                stack.push(new Scope(indent, key));
            } else if (rest.startsWith("[") && rest.endsWith("]")) {
                String inner = rest.substring(1, rest.length() - 1).trim();
                String fullKey = joinKey(currentPrefix(stack), key);
                if (!inner.isEmpty()) {
                    String[] items = inner.split(",");
                    StringBuilder joined = new StringBuilder();
                    for (int i = 0; i < items.length; i++) {
                        String val = unquote(items[i].trim());
                        out.put(fullKey + "[" + i + "]", val);
                        if (i > 0) joined.append(',');
                        joined.append(val);
                    }
                    out.put(fullKey, joined.toString());
                } else {
                    out.put(fullKey, "");
                }
            } else {
                String fullKey = joinKey(currentPrefix(stack), key);
                out.put(fullKey, unquote(rest));
            }
        }
        return out;
    }

    private static String currentPrefix(Deque<Scope> stack) {
        if (stack.isEmpty()) return "";
        List<String> keys = new ArrayList<>(stack.size());
        stack.descendingIterator().forEachRemaining(s -> keys.add(s.key()));
        return String.join(".", keys);
    }

    private static String joinKey(String prefix, String key) {
        return prefix.isEmpty() ? key : prefix + "." + key;
    }

    private static int countLeadingSpaces(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        return i;
    }

    private static int findKeyColon(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (c == ':' && !inSingle && !inDouble) {
                if (i + 1 == s.length() || Character.isWhitespace(s.charAt(i + 1))) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String stripComment(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (c == '#' && !inSingle && !inDouble && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }
}
