package com.llmcopilot.review;

import com.llmcopilot.review.CodeReview.Finding;
import com.llmcopilot.review.CodeReview.Severity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for review prompts and reading findings back. Mirrors codeReview.test.ts. */
class CodeReviewTest {

    @Test void numbersFromTheGivenLinePadded() {
        assertEquals(" 9 | a\n10 | b", CodeReview.numberLines("a\nb", 9));
    }

    @Test void givesEverySurvivingLineItsNewNumber() {
        String diff = String.join("\n",
            "diff --git a/src/a.ts b/src/a.ts",
            "index 1..2 100644",
            "--- a/src/a.ts",
            "+++ b/src/a.ts",
            "@@ -10,3 +10,3 @@ function f() {",
            " keep",
            "-old",
            "+new",
            " tail");
        assertEquals(String.join("\n",
            "=== src/a.ts",
            "   …",
            "   10   keep",
            "      - old",
            "   11 + new",
            "   12   tail"), CodeReview.annotateDiff(diff));
    }

    @Test void leavesOutDeletedFiles() {
        String diff = "diff --git a/x b/x\ndeleted file mode 100644\n--- a/x\n+++ /dev/null\n@@ -1 +0,0 @@\n-gone";
        assertEquals("   …\n      - gone", CodeReview.annotateDiff(diff));
    }

    @Test void keepsRemovedAndAddedLinesThatLookLikeFileHeaders() {
        String diff = String.join("\n",
            "diff --git a/q.sql b/q.sql",
            "--- a/q.sql",
            "+++ b/q.sql",
            "@@ -1,3 +1,3 @@",
            "--- old comment",
            "+++ counter",
            " select 1;",
            " from t;");
        assertEquals(String.join("\n",
            "=== q.sql",
            "   …",
            "      - -- old comment",
            "    1 + ++ counter",
            "    2   select 1;",
            "    3   from t;"), CodeReview.annotateDiff(diff));
    }

    @Test void readsTheNextFileAfterAHunkEnds() {
        String diff = String.join("\n",
            "diff --git a/a b/a", "--- a/a", "+++ b/a", "@@ -1 +1 @@", "-x", "+y",
            "\\ No newline at end of file",
            "diff --git a/b b/b", "--- a/b", "+++ b/b", "@@ -5,0 +6,1 @@", "+z");
        assertEquals(String.join("\n", "=== a", "   …", "      - x", "    1 + y", "=== b", "   …", "    6 + z"),
            CodeReview.annotateDiff(diff));
    }

    @Test void readsTheRequestedFormatAndItsCommonVariations() {
        List<Finding> findings = CodeReview.parseFindings(String.join("\n",
            "src/a.ts:12: error: Promise is not awaited.",
            "- `src/b.py:3: warning: Bare except hides errors.`",
            "40: suggestion: Name this constant.",
            "[src/c.go:7] - info - Consider a context timeout.",
            "Overall the change looks fine."));
        assertEquals(List.of(
            new Finding("src/a.ts", 12, Severity.ERROR, "Promise is not awaited."),
            new Finding("src/b.py", 3, Severity.WARNING, "Bare except hides errors."),
            new Finding(null, 40, Severity.INFO, "Name this constant."),
            new Finding("src/c.go", 7, Severity.INFO, "Consider a context timeout.")), findings);
    }

    @Test void findsNothingInNoIssues() {
        assertEquals(List.of(), CodeReview.parseFindings("NO ISSUES"));
    }

    @Test void atLeastKeepsWhatMeetsTheFloor() {
        List<Finding> findings = List.of(
            new Finding(null, 1, Severity.INFO, "a"),
            new Finding(null, 2, Severity.WARNING, "b"),
            new Finding(null, 3, Severity.ERROR, "c"));
        assertEquals(3, CodeReview.atLeast(findings, "info").size());
        assertEquals(List.of(2, 3), CodeReview.atLeast(findings, "warning").stream().map(Finding::line).toList());
        assertEquals(List.of(3), CodeReview.atLeast(findings, "error").stream().map(Finding::line).toList());
        assertEquals(3, CodeReview.atLeast(findings, "loud").size());
    }

    @Test void lastSelectedLineLeavesOutTheLineAWholeLineSelectionStopsAt() {
        assertEquals(8, CodeReview.lastSelectedLine(4, 9, 0));
        assertEquals(9, CodeReview.lastSelectedLine(4, 9, 3));
        assertEquals(4, CodeReview.lastSelectedLine(4, 4, 0));
    }

    @Test void newFileDiffReadsAsAnAddition() {
        String diff = CodeReview.newFileDiff("src/New.java", "one\ntwo\n");
        assertEquals("=== src/New.java\n   …\n    1 + one\n    2 + two", CodeReview.annotateDiff(diff));
    }

    @Test void newFileDiffSkipsEmptyAndBinaryFiles() {
        assertEquals("", CodeReview.newFileDiff("a", ""));
        assertEquals("", CodeReview.newFileDiff("a", "PNG\0\0"));
    }
}
