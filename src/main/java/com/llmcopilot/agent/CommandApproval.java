package com.llmcopilot.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Which agent commands run without asking. Mirrors commandApproval.ts: a rule
 * is a command prefix or a /regex/, set to allow it or to refuse it outright.
 * In the settings each rule is one line, and a leading {@code !} refuses:
 *
 * <pre>
 * npm test
 * git status
 * /^git (log|diff)\b/
 * !rm
 * </pre>
 *
 * A chained command line is allowed only if every part is, and refused if any
 * part is. Anything with $(…) or backticks always asks.
 */
public final class CommandApproval {

    private CommandApproval() {}

    public enum Verdict { ALLOW, DENY, ASK }

    private static final Pattern REGEX_RULE = Pattern.compile("^/(.+)/([a-z]*)$");

    /** One rule per line; {@code !} in front refuses, blank lines and {@code #} comments are skipped. */
    public static Map<String, Boolean> parseRules(String text) {
        Map<String, Boolean> rules = new LinkedHashMap<>();
        if (text == null) return rules;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            boolean deny = line.startsWith("!");
            String rule = deny ? line.substring(1).trim() : line;
            if (!rule.isEmpty()) rules.put(rule, !deny);
        }
        return rules;
    }

    /** Split a command line on ;, &&, ||, | and newlines, outside of quotes. */
    public static List<String> splitCommandLine(String line) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                current.append(ch);
                if (ch == '\\' && quote == '"' && i + 1 < line.length()) current.append(line.charAt(++i));
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '"' || ch == '\'') { quote = ch; current.append(ch); continue; }
            if (ch == '\\' && i + 1 < line.length()) { current.append(ch).append(line.charAt(++i)); continue; }
            char next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
            if (ch == ';' || ch == '\n' || ch == '|' || (ch == '&' && next == '&')) {
                if (!current.toString().isBlank()) parts.add(current.toString().trim());
                current.setLength(0);
                if ((ch == '|' || ch == '&') && next == ch) i++;
                continue;
            }
            current.append(ch);
        }
        if (!current.toString().isBlank()) parts.add(current.toString().trim());
        return parts;
    }

    static boolean matches(String command, String rule) {
        Matcher regex = REGEX_RULE.matcher(rule);
        if (regex.matches()) {
            int flags = regex.group(2).contains("i") ? Pattern.CASE_INSENSITIVE : 0;
            try { return Pattern.compile(regex.group(1), flags).matcher(command).find(); }
            catch (PatternSyntaxException e) { return false; }
        }
        String prefix = rule.trim();
        return !prefix.isEmpty() && (command.equals(prefix) || command.startsWith(prefix + " "));
    }

    private static Verdict verdictFor(String command, Map<String, Boolean> rules) {
        boolean allowed = false;
        for (Map.Entry<String, Boolean> rule : rules.entrySet()) {
            if (rule.getValue() == null || !matches(command, rule.getKey())) continue;
            if (!rule.getValue()) return Verdict.DENY;
            allowed = true;
        }
        return allowed ? Verdict.ALLOW : Verdict.ASK;
    }

    public static Verdict judge(String line, Map<String, Boolean> rules) {
        List<String> parts = splitCommandLine(line);
        if (parts.isEmpty()) return Verdict.ASK;
        boolean all = true;
        for (String part : parts) {
            Verdict v = verdictFor(part, rules);
            if (v == Verdict.DENY) return Verdict.DENY;
            if (v != Verdict.ALLOW) all = false;
        }
        if (line.contains("$(") || line.contains("`")) return Verdict.ASK;
        return all ? Verdict.ALLOW : Verdict.ASK;
    }
}
