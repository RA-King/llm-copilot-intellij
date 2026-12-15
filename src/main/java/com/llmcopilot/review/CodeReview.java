package com.llmcopilot.review;

import com.llmcopilot.services.LLMClient.ChatMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Review of a selection or of the uncommitted changes, answered as findings
 * pinned to lines. The model is shown every line with the number it has in
 * the file as it now stands, so the numbers it quotes back can be trusted
 * without it counting through diff hunks. Mirrors codeReview.ts.
 */
public final class CodeReview {

    private CodeReview() {}

    public enum Severity { ERROR, WARNING, INFO }

    /** {@code file} is null when reviewing a single file; {@code line} is one-based. */
    public record Finding(String file, int line, Severity severity, String message) {}

    /** Findings at least as severe as {@code minimum} ("info", "warning" or "error"); anything else keeps them all. */
    public static List<Finding> atLeast(List<Finding> findings, String minimum) {
        int floor = rank(minimum == null ? "" : minimum.trim().toLowerCase(Locale.ROOT));
        return findings.stream().filter(f -> rank(f.severity().name().toLowerCase(Locale.ROOT)) >= floor).toList();
    }

    private static int rank(String severity) {
        return switch (severity) {
            case "error" -> 2;
            case "warning" -> 1;
            default -> 0;
        };
    }

    /**
     * The last line a selection really covers. A selection made by dragging
     * down a run of whole lines ends at column 0 of the line below, which it
     * does not include.
     */
    public static int lastSelectedLine(int startLine, int endLine, int endColumn) {
        return endColumn == 0 && endLine > startLine ? endLine - 1 : endLine;
    }

    /** A unified diff that adds {@code text} as the new file {@code file}, for files git does not track yet. */
    public static String newFileDiff(String file, String text) {
        if (text.indexOf('\0') >= 0) return "";
        String body = text.replace("\r\n", "\n");
        if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        if (body.isEmpty()) return "";
        String[] lines = body.split("\n", -1);
        StringBuilder out = new StringBuilder()
            .append("diff --git a/").append(file).append(" b/").append(file).append('\n')
            .append("new file mode 100644\n--- /dev/null\n+++ b/").append(file).append('\n')
            .append("@@ -0,0 +1,").append(lines.length).append(" @@\n");
        for (String line : lines) out.append('+').append(line).append('\n');
        return out.toString();
    }

    /** Prefix each line with its one-based number, starting from {@code firstLine}. */
    public static String numberLines(String code, int firstLine) {
        String[] lines = code.split("\n", -1);
        int width = String.valueOf(firstLine + lines.length - 1).length();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            out.append(pad(String.valueOf(firstLine + i), width)).append(" | ").append(lines[i]);
        }
        return out.toString();
    }

    private static String pad(String s, int width) {
        return " ".repeat(Math.max(0, width - s.length())) + s;
    }

    private static final Pattern HUNK = Pattern.compile("^@@ -\\d+(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");

    /**
     * A unified diff rewritten so every line still in the file carries its new
     * line number and removed lines are marked but unnumbered.
     */
    public static String annotateDiff(String diff) {
        List<String> out = new ArrayList<>();
        int newLine = 0;
        // Lines still to come in the current hunk, old side and new side. While either
        // is above zero, "--- x" is a removed "-- x" (an SQL comment, say), not a header.
        int oldLeft = 0;
        int newLeft = 0;

        for (String line : diff.replace("\r\n", "\n").split("\n", -1)) {
            if (oldLeft > 0 || newLeft > 0) {
                if (line.startsWith("+")) {
                    out.add(pad(String.valueOf(newLine++), 5) + " + " + line.substring(1));
                    newLeft--;
                    continue;
                }
                if (line.startsWith("-")) {
                    out.add("      - " + line.substring(1));
                    oldLeft--;
                    continue;
                }
                if (line.startsWith(" ") || line.isEmpty()) {
                    out.add(pad(String.valueOf(newLine++), 5) + "   " + (line.isEmpty() ? "" : line.substring(1)));
                    oldLeft--;
                    newLeft--;
                    continue;
                }
                if (line.startsWith("\\")) continue;
                // Anything else means the hunk ended early; read it as a header.
                oldLeft = newLeft = 0;
            }

            if (line.startsWith("+++ ")) {
                String target = line.substring(4).replaceFirst("^b/", "");
                if (!target.equals("/dev/null")) out.add("=== " + target);
                continue;
            }

            Matcher hunk = HUNK.matcher(line);
            if (hunk.find()) {
                oldLeft = hunk.group(1) == null ? 1 : Integer.parseInt(hunk.group(1));
                newLine = Integer.parseInt(hunk.group(2));
                newLeft = hunk.group(3) == null ? 1 : Integer.parseInt(hunk.group(3));
                out.add("   …");
            }
        }
        return String.join("\n", out);
    }

    private static final String FORMAT =
        "Report each problem on its own line, exactly as:\n" +
        "path/to/file.ext:LINE: severity: message\n\n" +
        "severity is one of error, warning or info. LINE is the number shown beside the code. " +
        "The message says what is wrong and what to do instead, in one or two sentences. " +
        "Report real defects first — bugs, unhandled errors, security problems, races, wrong edge cases — " +
        "then maintainability problems that matter. Do not comment on formatting or style a linter would catch, " +
        "and do not praise. If there is nothing worth raising, reply with exactly: NO ISSUES";

    public static List<ChatMessage> selectionPrompt(String code, String language, String file, int firstLine) {
        return List.of(
            new ChatMessage("system", "You are a meticulous senior " + language + " code reviewer.\n\n" + FORMAT),
            new ChatMessage("user", "Review this code from " + file + ":\n\n" + numberLines(code, firstLine)));
    }

    public static List<ChatMessage> changesPrompt(String annotatedDiff) {
        return List.of(
            new ChatMessage("system",
                "You are a meticulous senior code reviewer reviewing uncommitted changes. " +
                "Lines marked + were added, lines marked - were removed, the rest are unchanged context. " +
                "Review only what the change introduces or breaks.\n\n" + FORMAT),
            new ChatMessage("user", "Review these changes:\n\n" + annotatedDiff));
    }

    private static final Pattern FINDING = Pattern.compile(
        "^(?:\\[?([^\\s:\\]]+?)]?:)?\\s*(?:line\\s+)?(\\d+)]?\\s*[:\\-–]\\s*(error|warning|info|note|suggestion)\\s*[:\\-–]\\s*(.+)$",
        Pattern.CASE_INSENSITIVE);

    public static List<Finding> parseFindings(String reply) {
        List<Finding> findings = new ArrayList<>();
        for (String raw : reply.split("\n")) {
            String line = raw.trim().replaceFirst("^[-*•]\\s+", "").replace("`", "");
            Matcher m = FINDING.matcher(line);
            if (!m.matches()) continue;
            String severity = m.group(3).toLowerCase(Locale.ROOT);
            findings.add(new Finding(
                m.group(1),
                Integer.parseInt(m.group(2)),
                severity.equals("error") ? Severity.ERROR : severity.equals("warning") ? Severity.WARNING : Severity.INFO,
                m.group(4).trim()));
        }
        return findings;
    }
}
