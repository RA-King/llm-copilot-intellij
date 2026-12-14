package com.llmcopilot.settings;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.ui.components.*;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.util.Objects;

public class LLMCopilotConfigurable implements Configurable {

    private JBTextField  fldModel, fldBaseUrl, fldClaudeBaseUrl, fldClaudePath, fldTestFW, fldEnabledLangs;
    private JBTextField  fldApiKey;   // plain text field — JBPasswordField has no int constructor
    private JBCheckBox   chkEnabled, chkAutoTrigger, chkStatusBar, chkPsiContext, chkIntentInference;
    private JBCheckBox   chkErrorAssist, chkErrorAutoOffer, chkErrorDeepContext;
    private JBCheckBox   chkAdaptiveDebounce, chkProjectIndex, chkCustomInstructions, chkNextEdit;
    private JSpinner     spnMaxTokens, spnTemperature, spnDebounce, spnErrorSolutions, spnErrorContext;
    private JSpinner     spnMinDebounce, spnStatementLines, spnBlockLines, spnMinIdentifier, spnNextEditDebounce;
    private JSpinner     spnIndexMaxFiles, spnIndexMaxFileKb, spnProjectChars;
    private JSpinner     spnAgentSteps, spnAgentTimeout;
    private JBTextArea   txtAgentAutoApprove;
    private ComboBox<String> cmbReviewSeverity;
    private ComboBox<String> cmbProvider;

    private static final String[] PROVIDERS = {
        "ollama","openai","anthropic","gemini","deepseek","grok",
        "claudecode","mistral","groq","openrouter","lmstudio","azure","custom"
    };

    @Nls @Override public String getDisplayName() { return "LLM Copilot"; }

    @Override public @Nullable JComponent createComponent() {
        cmbProvider      = new ComboBox<>(PROVIDERS);
        fldModel         = new JBTextField(30);
        fldApiKey        = new JBTextField(30);  // Use plain text field
        fldBaseUrl       = new JBTextField(30);
        fldClaudeBaseUrl = new JBTextField(30);
        fldClaudePath    = new JBTextField(30);
        fldTestFW        = new JBTextField(20);
        fldEnabledLangs  = new JBTextField(30);
        chkEnabled       = new JBCheckBox("Enable LLM Copilot");
        chkAutoTrigger   = new JBCheckBox("Auto-trigger completions");
        chkStatusBar     = new JBCheckBox("Show status bar widget");
        chkIntentInference = new JBCheckBox("Infer what the code so far is working towards");
        chkIntentInference.setToolTipText(
            "<html>Reads the job in the enclosing declaration's name, the parameters and locals "
          + "nothing has used yet, the block the caret sits in and an unsatisfied return type, "
          + "then tells the model what the next statement most likely does.</html>");
        chkCustomInstructions = new JBCheckBox("Follow the repository's instruction files in chat");
        chkCustomInstructions.setToolTipText(
            "<html>.github/copilot-instructions.md and AGENTS.md always; .github/instructions/*.instructions.md "
          + "for files matching their applyTo globs. Prompt files in .github/prompts become chat slash commands.</html>");
        chkPsiContext    = new JBCheckBox("Use IDE code analysis for completion context");
        chkPsiContext.setToolTipText(
            "Resolve the enclosing signature and referenced declarations through the language's "
            + "parser, so completions match real types. Results are cached per region; turn off "
            + "for the lowest possible latency.");
        chkErrorAssist   = new JBCheckBox("Offer solutions for run, debug and terminal errors");
        chkErrorAssist.setToolTipText(
            "Reads a failed run or a selected error, resolves the files its trace names, and lists "
            + "candidate fixes. Choosing one carries the error and its code into the chat window.");
        chkErrorAutoOffer = new JBCheckBox("Notify as soon as something fails");
        chkErrorAutoOffer.setToolTipText(
            "Off: reach the pane from the console context menu or Ctrl+Alt+E instead.");
        chkErrorDeepContext = new JBCheckBox("Send what the rest of the project says about the error");
        chkErrorDeepContext.setToolTipText(
            "<html>Looks up where the names in the failure are declared, lists the files that import "
          + "the failing one, and attaches the project manifest, so the answer is written against the "
          + "real signatures instead of plausible ones. Needs the project index.</html>");
        spnErrorSolutions = new JSpinner(new SpinnerNumberModel(4, 2, 8, 1));
        spnErrorContext   = new JSpinner(new SpinnerNumberModel(40, 10, 200, 5));

        chkAdaptiveDebounce = new JBCheckBox("Set the wait from how fast the model actually answers");
        chkAdaptiveDebounce.setToolTipText(
            "<html>A fixed debounce is a guess at a number that depends entirely on the model behind "
          + "it. With this on, the wait moves between the minimum below and the debounce above, "
          + "based on the median round trip measured so far.</html>");
        spnMinDebounce    = new JSpinner(new SpinnerNumberModel(150, 0, 2000, 25));
        spnStatementLines = new JSpinner(new SpinnerNumberModel(3, 1, 40, 1));
        spnBlockLines     = new JSpinner(new SpinnerNumberModel(12, 1, 80, 1));
        spnMinIdentifier  = new JSpinner(new SpinnerNumberModel(2, 0, 8, 1));
        chkNextEdit = new JBCheckBox("Suggest the next edit anywhere in the file");
        chkNextEdit.setToolTipText(
            "<html>After an edit and a pause, predict the edit that follows from it — the other uses of "
          + "something renamed, a call site of a changed signature — and show it in place. Tab jumps to it, "
          + "Tab again applies it, Escape dismisses it. Each pause after an edit costs one request.</html>");
        spnNextEditDebounce = new JSpinner(new SpinnerNumberModel(800, 200, 5000, 100));
        spnAgentSteps       = new JSpinner(new SpinnerNumberModel(25, 3, 100, 1));
        spnAgentTimeout     = new JSpinner(new SpinnerNumberModel(120, 5, 1800, 5));
        txtAgentAutoApprove = new JBTextArea(4, 40);
        txtAgentAutoApprove.setToolTipText(
            "<html>One rule per line. A command prefix such as <code>npm test</code>, or a regular expression "
          + "written as <code>/^git (status|diff)\\b/</code>, runs without asking. Put <code>!</code> in front "
          + "(<code>!rm</code>) and the agent may never run it. A chained line such as <code>a &amp;&amp; b</code> "
          + "runs unasked only if every part is allowed; refusals win over everything.</html>");
        cmbReviewSeverity = new ComboBox<>(new String[] { "info", "warning", "error" });
        cmbReviewSeverity.setToolTipText("Least severe review comment to show. Possible secrets are always shown.");

        chkProjectIndex   = new JBCheckBox("Index the whole project");
        chkProjectIndex.setToolTipText(
            "<html>Reads every declaration and import in the project once, in the background, so a "
          + "completion or an error answer can use the real signature of anything in the codebase. "
          + "Tools \u2192 LLM Copilot: Project Index Status shows what it holds.</html>");
        spnIndexMaxFiles  = new JSpinner(new SpinnerNumberModel(4000, 100, 50000, 100));
        spnIndexMaxFileKb = new JSpinner(new SpinnerNumberModel(256, 16, 4096, 16));
        spnProjectChars   = new JSpinner(new SpinnerNumberModel(2400, 0, 20000, 200));
        spnMaxTokens     = new JSpinner(new SpinnerNumberModel(256, 10, 4096, 10));
        spnTemperature   = new JSpinner(new SpinnerNumberModel(0.2, 0.0, 2.0, 0.05));
        spnDebounce      = new JSpinner(new SpinnerNumberModel(600, 100, 3000, 100));
        ((JSpinner.NumberEditor) spnTemperature.getEditor()).getFormat().setMaximumFractionDigits(2);

        JPanel panel = FormBuilder.createFormBuilder()
            .addComponent(chkEnabled)
            .addSeparator()
            .addLabeledComponent("Provider:",           cmbProvider)
            .addLabeledComponent("Model:",              fldModel)
            .addLabeledComponent("API Key:",            fldApiKey)
            .addLabeledComponent("Base URL:",           fldBaseUrl)
            .addSeparator()
            .addComponent(new JBLabel("<html><b>Claude Code</b></html>"))
            .addLabeledComponent("Claude Code URL:",    fldClaudeBaseUrl)
            .addLabeledComponent("API Path override:",  fldClaudePath)
            .addComponent(new JBLabel("<html><i>e.g. /v1/messages or /v1/chat/completions</i></html>"))
            .addSeparator()
            .addLabeledComponent("Max tokens:",         spnMaxTokens)
            .addLabeledComponent("Temperature:",        spnTemperature)
            .addLabeledComponent("Debounce (ms):",      spnDebounce)
            .addSeparator()
            .addComponent(chkAutoTrigger)
            .addComponent(chkPsiContext)
            .addComponent(chkIntentInference)
            .addComponent(chkStatusBar)
            .addComponent(chkCustomInstructions)
            .addLabeledComponent("Agent step limit:",        spnAgentSteps)
            .addLabeledComponent("Agent command timeout (s):", spnAgentTimeout)
            .addLabeledComponent("Agent commands run without asking (!rule to refuse):",
                new JBScrollPane(txtAgentAutoApprove), true)
            .addLabeledComponent("Review comments shown from:", cmbReviewSeverity)
            .addSeparator()
            .addComponent(new JBLabel("<html><b>Ghost text</b></html>"))
            .addComponent(chkAdaptiveDebounce)
            .addLabeledComponent("Shortest wait (ms):",   spnMinDebounce)
            .addLabeledComponent("Max statement lines:",  spnStatementLines)
            .addLabeledComponent("Max block lines:",      spnBlockLines)
            .addLabeledComponent("Min identifier chars:", spnMinIdentifier)
            .addComponent(chkNextEdit)
            .addLabeledComponent("Next edit wait (ms):",  spnNextEditDebounce)
            .addSeparator()
            .addComponent(new JBLabel("<html><b>Project index</b></html>"))
            .addComponent(chkProjectIndex)
            .addLabeledComponent("Max files:",            spnIndexMaxFiles)
            .addLabeledComponent("Max file size (KB):",   spnIndexMaxFileKb)
            .addLabeledComponent("Chars per completion:", spnProjectChars)
            .addSeparator()
            .addComponent(new JBLabel("<html><b>Error assistance</b></html>"))
            .addComponent(chkErrorAssist)
            .addComponent(chkErrorAutoOffer)
            .addComponent(chkErrorDeepContext)
            .addLabeledComponent("Candidate fixes:",    spnErrorSolutions)
            .addLabeledComponent("Source context lines:", spnErrorContext)
            .addSeparator()
            .addLabeledComponent("Test framework:",     fldTestFW)
            .addLabeledComponent("Enabled languages:",  fldEnabledLangs)
            .addComponentFillVertically(new JPanel(), 0)
            .getPanel();

        return new JScrollPane(panel);
    }

    @Override public boolean isModified() {
        LLMCopilotSettings s = LLMCopilotSettings.getInstance();
        LLMCopilotSettings.State st = s.myState;
        return st.enabled          != chkEnabled.isSelected()
            || !st.provider.equals(cmbProvider.getItem())
            || !st.model.equals(fldModel.getText())
            || !st.apiKey.equals(fldApiKey.getText())
            || !st.baseUrl.equals(fldBaseUrl.getText())
            || !st.claudeCodeBaseUrl.equals(fldClaudeBaseUrl.getText())
            || !st.claudeCodeApiPath.equals(fldClaudePath.getText())
            || st.maxTokens        != (int)    spnMaxTokens.getValue()
            || st.temperature      != (double) spnTemperature.getValue()
            || st.debounceMs       != (int)    spnDebounce.getValue()
            || st.autoTrigger      != chkAutoTrigger.isSelected()
            || st.psiContext       != chkPsiContext.isSelected()
            || st.intentInference  != chkIntentInference.isSelected()
            || st.showStatusBar    != chkStatusBar.isSelected()
            || st.errorAssistEnabled   != chkErrorAssist.isSelected()
            || st.errorAssistAutoOffer != chkErrorAutoOffer.isSelected()
            || st.errorSolutionCount   != (int) spnErrorSolutions.getValue()
            || st.errorContextLines    != (int) spnErrorContext.getValue()
            || st.errorDeepContext     != chkErrorDeepContext.isSelected()
            || st.adaptiveDebounce     != chkAdaptiveDebounce.isSelected()
            || st.minDebounceMs        != (int) spnMinDebounce.getValue()
            || st.maxStatementLines    != (int) spnStatementLines.getValue()
            || st.maxBlockLines        != (int) spnBlockLines.getValue()
            || st.minIdentifierChars   != (int) spnMinIdentifier.getValue()
            || st.nextEditEnabled      != chkNextEdit.isSelected()
            || st.nextEditDebounceMs   != (int) spnNextEditDebounce.getValue()
            || st.projectIndexEnabled  != chkProjectIndex.isSelected()
            || st.customInstructions   != chkCustomInstructions.isSelected()
            || st.agentMaxSteps        != (int) spnAgentSteps.getValue()
            || st.agentCommandTimeoutSeconds != (int) spnAgentTimeout.getValue()
            || !Objects.equals(st.agentAutoApprove, txtAgentAutoApprove.getText())
            || !Objects.equals(st.reviewMinimumSeverity, cmbReviewSeverity.getSelectedItem())
            || st.projectIndexMaxFiles != (int) spnIndexMaxFiles.getValue()
            || st.projectIndexMaxFileKb != (int) spnIndexMaxFileKb.getValue()
            || st.projectCompletionChars != (int) spnProjectChars.getValue()
            || !st.testFramework.equals(fldTestFW.getText())
            || !st.enabledLanguages.equals(fldEnabledLangs.getText());
    }

    @Override public void apply() {
        LLMCopilotSettings.State st = LLMCopilotSettings.getInstance().myState;
        st.enabled          = chkEnabled.isSelected();
        st.provider         = (String) cmbProvider.getItem();
        st.model            = fldModel.getText().trim();
        st.apiKey           = fldApiKey.getText().trim();
        st.baseUrl          = fldBaseUrl.getText().trim();
        st.claudeCodeBaseUrl= fldClaudeBaseUrl.getText().trim();
        st.claudeCodeApiPath= fldClaudePath.getText().trim();
        st.maxTokens        = (int)    spnMaxTokens.getValue();
        st.temperature      = (double) spnTemperature.getValue();
        st.debounceMs       = (int)    spnDebounce.getValue();
        st.autoTrigger      = chkAutoTrigger.isSelected();
        st.psiContext       = chkPsiContext.isSelected();
        st.intentInference  = chkIntentInference.isSelected();
        st.showStatusBar    = chkStatusBar.isSelected();
        st.errorAssistEnabled   = chkErrorAssist.isSelected();
        st.errorAssistAutoOffer = chkErrorAutoOffer.isSelected();
        st.errorSolutionCount   = (int) spnErrorSolutions.getValue();
        st.errorContextLines    = (int) spnErrorContext.getValue();
        st.errorDeepContext     = chkErrorDeepContext.isSelected();
        st.adaptiveDebounce     = chkAdaptiveDebounce.isSelected();
        st.minDebounceMs        = (int) spnMinDebounce.getValue();
        st.maxStatementLines    = (int) spnStatementLines.getValue();
        st.maxBlockLines        = (int) spnBlockLines.getValue();
        st.minIdentifierChars   = (int) spnMinIdentifier.getValue();
        st.nextEditEnabled      = chkNextEdit.isSelected();
        st.nextEditDebounceMs   = (int) spnNextEditDebounce.getValue();
        st.projectIndexEnabled  = chkProjectIndex.isSelected();
        st.customInstructions   = chkCustomInstructions.isSelected();
        st.agentMaxSteps        = (int) spnAgentSteps.getValue();
        st.agentCommandTimeoutSeconds = (int) spnAgentTimeout.getValue();
        st.agentAutoApprove     = txtAgentAutoApprove.getText();
        st.reviewMinimumSeverity = (String) cmbReviewSeverity.getSelectedItem();
        st.projectIndexMaxFiles = (int) spnIndexMaxFiles.getValue();
        st.projectIndexMaxFileKb = (int) spnIndexMaxFileKb.getValue();
        st.projectCompletionChars = (int) spnProjectChars.getValue();
        st.testFramework    = fldTestFW.getText().trim();
        st.enabledLanguages = fldEnabledLangs.getText().trim();
    }

    @Override public void reset() {
        LLMCopilotSettings.State st = LLMCopilotSettings.getInstance().myState;
        chkEnabled.setSelected(st.enabled);
        cmbProvider.setItem(st.provider);
        fldModel.setText(st.model);
        fldApiKey.setText(st.apiKey);
        fldBaseUrl.setText(st.baseUrl);
        fldClaudeBaseUrl.setText(st.claudeCodeBaseUrl);
        fldClaudePath.setText(st.claudeCodeApiPath);
        spnMaxTokens.setValue(st.maxTokens);
        spnTemperature.setValue(st.temperature);
        spnDebounce.setValue(st.debounceMs);
        chkAutoTrigger.setSelected(st.autoTrigger);
        chkPsiContext.setSelected(st.psiContext);
        chkIntentInference.setSelected(st.intentInference);
        chkStatusBar.setSelected(st.showStatusBar);
        chkErrorAssist.setSelected(st.errorAssistEnabled);
        chkErrorAutoOffer.setSelected(st.errorAssistAutoOffer);
        spnErrorSolutions.setValue(st.errorSolutionCount);
        spnErrorContext.setValue(st.errorContextLines);
        chkErrorDeepContext.setSelected(st.errorDeepContext);
        chkAdaptiveDebounce.setSelected(st.adaptiveDebounce);
        spnMinDebounce.setValue(st.minDebounceMs);
        spnStatementLines.setValue(st.maxStatementLines);
        spnBlockLines.setValue(st.maxBlockLines);
        spnMinIdentifier.setValue(st.minIdentifierChars);
        chkNextEdit.setSelected(st.nextEditEnabled);
        spnNextEditDebounce.setValue(st.nextEditDebounceMs);
        chkProjectIndex.setSelected(st.projectIndexEnabled);
        chkCustomInstructions.setSelected(st.customInstructions);
        spnAgentSteps.setValue(st.agentMaxSteps);
        spnAgentTimeout.setValue(st.agentCommandTimeoutSeconds);
        txtAgentAutoApprove.setText(st.agentAutoApprove == null ? "" : st.agentAutoApprove);
        cmbReviewSeverity.setSelectedItem(st.reviewMinimumSeverity == null ? "info" : st.reviewMinimumSeverity);
        spnIndexMaxFiles.setValue(st.projectIndexMaxFiles);
        spnIndexMaxFileKb.setValue(st.projectIndexMaxFileKb);
        spnProjectChars.setValue(st.projectCompletionChars);
        fldTestFW.setText(st.testFramework);
        fldEnabledLangs.setText(st.enabledLanguages);
    }
}
