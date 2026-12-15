package com.llmcopilot.agent;

import com.llmcopilot.agent.CommandApproval.Verdict;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CommandApprovalTest {

    private final Map<String, Boolean> rules = CommandApproval.parseRules(
        "npm test\ngit status\n!rm\n/^git (log|diff)\\b/\n\n# a comment\n");

    @Test void parsesOneRulePerLine() {
        assertEquals(Map.of("npm test", true, "git status", true, "rm", false, "/^git (log|diff)\\b/", true), rules);
    }

    @Test void splitsOnSeparatorsOutsideQuotes() {
        assertEquals(List.of("npm ci", "npm test", "git status", "head -5"),
            CommandApproval.splitCommandLine("npm ci && npm test; git status | head -5"));
        assertEquals(List.of("grep \"a && b\" src", "echo 'x|y'"),
            CommandApproval.splitCommandLine("grep \"a && b\" src; echo 'x|y'"));
        assertEquals(List.of("make", "true"), CommandApproval.splitCommandLine("make || true"));
    }

    @Test void allowsAnAllowedPrefix() {
        assertEquals(Verdict.ALLOW, CommandApproval.judge("npm test -- --watch=false", rules));
    }

    @Test void doesNotMatchInsideAWord() {
        assertEquals(Verdict.ASK, CommandApproval.judge("npm tests", rules));
        assertEquals(Verdict.ASK, CommandApproval.judge("rmdir build", rules));
    }

    @Test void matchesRegexRules() {
        assertEquals(Verdict.ALLOW, CommandApproval.judge("git log --oneline", rules));
        assertEquals(Verdict.ASK, CommandApproval.judge("git push", rules));
    }

    @Test void needsEveryPartOfAChain() {
        assertEquals(Verdict.ALLOW, CommandApproval.judge("git status && npm test", rules));
        assertEquals(Verdict.ASK, CommandApproval.judge("git status && npm publish", rules));
    }

    @Test void refusesAChainWithAnyRefusedPart() {
        assertEquals(Verdict.DENY, CommandApproval.judge("npm test && rm -rf build", rules));
    }

    @Test void alwaysAsksForSubstitution() {
        assertEquals(Verdict.ASK, CommandApproval.judge("npm test $(cat args)", rules));
        assertEquals(Verdict.ASK, CommandApproval.judge("git status `whoami`", rules));
    }

    @Test void refusalWins() {
        Map<String, Boolean> r = new HashMap<>();
        r.put("npm", true);
        r.put("npm test", false);
        assertEquals(Verdict.DENY, CommandApproval.judge("npm test", r));
    }

    @Test void ignoresBrokenRegex() {
        assertEquals(Verdict.ASK, CommandApproval.judge("npm test", Map.of("/(/", true)));
    }
}
