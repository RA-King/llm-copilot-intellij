package com.llmcopilot.chat;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.ui.Messages;
import com.llmcopilot.actions.ProblemsAtCaret;
import com.llmcopilot.agent.AgentProtocol;
import com.llmcopilot.agent.AgentSession;
import com.llmcopilot.agent.CommandApproval;
import com.llmcopilot.agent.WorkspaceTools;
import com.llmcopilot.settings.LLMCopilotSettings;
import com.llmcopilot.errors.CapturedError;
import com.llmcopilot.errors.ErrorCaptureService;
import com.llmcopilot.index.ProjectIndexService;
import com.llmcopilot.services.LLMClient;
import com.llmcopilot.services.PromptBuilder;
import com.llmcopilot.util.Git;

import javax.swing.*;
import javax.swing.text.*;
import java.awt.*;
import java.awt.event.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Full AI Chat panel — Junie AI Assistant level.
 *
 * Features:
 *  - Context bar: shows active file + selection info at all times
 *  - Slash commands: /fix /explain /refactor /test /doc /commit /help, plus the
 *    repository's own .github/prompts/*.prompt.md files
 *  - # references: #file:path #selection #codebase #problems #changes #terminalLastCommand
 *  - Repository instructions (.github/copilot-instructions.md and friends) in every request
 *  - Automatic selection context included in every message
 *  - Code proposals shown with Accept / Discard / Copy buttons
 *  - Accept replaces selection or inserts at caret in the active editor
 *  - Full conversation history with multi-turn context
 *  - Replies stream in as they are written, and can be stopped
 */
public class LLMChatPanel extends JPanel {

    private static final Map<String, LLMChatPanel> INSTANCES = new ConcurrentHashMap<>();

    private final Project   project;
    private final JPanel    messagesPanel;   // vertical box of message bubbles
    private final JScrollPane scrollPane;
    private final JTextArea inputArea;
    private final JButton   sendBtn, clearBtn, contextBtn;
    private final JLabel    contextLabel;    // shows "📄 file.java · 3 lines selected"

    /** Written from the background thread a reply arrives on, read on the EDT. */
    private final List<LLMClient.ChatMessage> history = new CopyOnWriteArrayList<>();
    /** Bumped when the conversation is cleared or rewound, so a reply still in flight is not recorded. */
    private final AtomicInteger conversation = new AtomicInteger();
    private boolean includeContext = true;   // toggled by context button
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean running = false;
    /** True while the request running is an agent task, which typing then steers. */
    private volatile boolean agentRunning = false;
    /** What the user typed for the agent run in progress; it reads these before its next turn. */
    private final List<String> steering = Collections.synchronizedList(new ArrayList<>());
    /** Requests made while another was running, started one by one once it is done. EDT only. */
    private final Deque<Queued> queued = new ArrayDeque<>();
    private final JPanel queuePanel = new JPanel();

    private record Queued(String label, Runnable start) {}
    private List<PromptFiles.PromptFile> promptFiles = List.of();
    private final JComboBox<String> modeBox = new JComboBox<>(new String[] { "Ask", "Agent" });
    /** Commands the user allowed for the life of this window. */
    private final Set<String> allowedCommands = ConcurrentHashMap.newKeySet();

    /** Characters of any one attachment sent with a message. */
    private static final int ATTACHMENT_BUDGET = 24_000;

    private static final ExecutorService BG = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "llm-chat-bg"); t.setDaemon(true); return t;
    });

    // Styles
    private static final Color COL_USER_BG   = new Color(232, 240, 255);
    private static final Color COL_USER_FG   = new Color(20, 60, 140);
    private static final Color COL_ASST_BG   = new Color(245, 245, 245);
    private static final Color COL_ASST_FG   = new Color(30, 30, 30);
    private static final Color COL_SYS_BG    = new Color(255, 250, 220);
    private static final Color COL_SYS_FG    = new Color(100, 80, 0);
    private static final Color COL_ERR_BG    = new Color(255, 235, 235);
    private static final Color COL_ERR_FG    = new Color(160, 0, 0);
    private static final Color COL_CODE_BG   = new Color(30, 30, 30);
    private static final Color COL_CODE_FG   = new Color(212, 212, 212);

    // ── Constructor ───────────────────────────────────────────────────────────

    public LLMChatPanel(Project project) {
        super(new BorderLayout(0, 0));
        this.project = project;
        INSTANCES.put(projectKey(project), this);

        // ── Context bar (top) ─────────────────────────────────────────────────
        contextLabel = new JLabel("  No file open");
        contextLabel.setFont(contextLabel.getFont().deriveFont(11f));
        contextLabel.setForeground(new Color(80, 80, 80));

        contextBtn = new JButton("⊞ Context ON");
        contextBtn.setFont(contextBtn.getFont().deriveFont(10f));
        contextBtn.setFocusPainted(false);
        contextBtn.setMargin(JBUI.insets(2, 6, 2, 6));
        contextBtn.addActionListener(e -> toggleContext());

        JPanel contextBar = new JPanel(new BorderLayout(4, 0));
        contextBar.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(200, 200, 200)),
            JBUI.Borders.empty(4, 6)));
        contextBar.setBackground(new Color(248, 248, 248));
        contextBar.add(contextLabel, BorderLayout.CENTER);
        contextBar.add(contextBtn,   BorderLayout.EAST);

        // ── Messages panel (scrollable vertical list) ─────────────────────────
        messagesPanel = new MessagesPanel();
        messagesPanel.setLayout(new BoxLayout(messagesPanel, BoxLayout.Y_AXIS));
        messagesPanel.setBackground(Color.WHITE);
        messagesPanel.setBorder(JBUI.Borders.empty(8, 8, 8, 8));

        scrollPane = new JScrollPane(messagesPanel);
        scrollPane.setBorder(BorderFactory.createEmptyBorder());
        scrollPane.getVerticalScrollBar().setUnitIncrement(16);
        // Bubbles re-wrap to fit, so there is never anything to scroll to sideways.
        scrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        // Widths are derived from the viewport, so every resize needs a fresh layout pass.
        scrollPane.getViewport().addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) {
                messagesPanel.revalidate();
                messagesPanel.repaint();
            }
        });

        appendSystemMessage("LLM Copilot ready. Type a message or use:\n" +
            "/fix — fix bugs\n/explain — explain code\n/refactor <instruction> — refactor\n" +
            "/test — generate tests\n/doc — generate doc comment\n/commit — commit message\n" +
            "/help — commands, prompt files and # references");

        // ── Input area ────────────────────────────────────────────────────────
        inputArea = new JTextArea(3, 50);
        inputArea.setLineWrap(true);
        inputArea.setWrapStyleWord(true);
        inputArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        inputArea.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(180, 180, 200), 1, true),
            BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        inputArea.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown()) {
                    e.consume();
                    onEnter(e.isControlDown() || e.isMetaDown());
                }
            }
        });

        sendBtn  = new JButton("Send ↵");
        clearBtn = new JButton("Clear");
        sendBtn.setBackground(new Color(60, 120, 220));
        sendBtn.setForeground(Color.WHITE);
        sendBtn.setFocusPainted(false);
        sendBtn.setFont(sendBtn.getFont().deriveFont(Font.BOLD));
        sendBtn.addActionListener(e -> { if (running) cancelled.set(true); else send(); });
        clearBtn.addActionListener(e -> clearAll());

        modeBox.setToolTipText("Ask answers questions; Agent reads, edits and runs commands to finish a task");
        modeBox.addActionListener(e -> inputArea.setToolTipText("Agent".equals(modeBox.getSelectedItem())
            ? "Describe a task — the agent reads, edits and runs commands to finish it" : null));

        JButton prevTurn = new JButton("↑");
        JButton nextTurn = new JButton("↓");
        prevTurn.setToolTipText("Previous question");
        nextTurn.setToolTipText("Next question");
        prevTurn.addActionListener(e -> jumpTurn(-1));
        nextTurn.addActionListener(e -> jumpTurn(1));

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        btnRow.add(prevTurn);
        btnRow.add(nextTurn);
        btnRow.add(modeBox);
        btnRow.add(clearBtn);
        btnRow.add(sendBtn);

        queuePanel.setLayout(new BoxLayout(queuePanel, BoxLayout.Y_AXIS));
        queuePanel.setVisible(false);

        JPanel inputRow = new JPanel(new BorderLayout(0, 4));
        inputRow.setBorder(JBUI.Borders.empty(6));
        inputRow.add(queuePanel, BorderLayout.NORTH);
        inputRow.add(new JBScrollPane(inputArea), BorderLayout.CENTER);
        inputRow.add(btnRow, BorderLayout.SOUTH);

        // ── Assemble ──────────────────────────────────────────────────────────
        add(contextBar,  BorderLayout.NORTH);
        add(scrollPane,  BorderLayout.CENTER);
        add(inputRow,    BorderLayout.SOUTH);

        // Refresh context bar every 2 seconds to track editor changes
        java.util.Timer refreshTimer = new java.util.Timer("llm-ctx-refresh", true);
        refreshTimer.scheduleAtFixedRate(new java.util.TimerTask() {
            @Override public void run() {
                ApplicationManager.getApplication().invokeLater(() -> refreshContextBar());
            }
        }, 1000, 2000);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    public static LLMChatPanel getInstance(Project p) {
        return p != null ? INSTANCES.get(projectKey(p)) : null;
    }

    /** Pre-fill the input box and optionally trigger send (used from actions) */
    public void askWith(String userMessage) {
        if (running) { enqueue(userMessage, () -> submit(userMessage)); return; }
        submit(userMessage.trim());
    }

    /** Called from actions that just want to show a result without requesting */
    public void appendAssistant(String text) {
        appendAssistantMessage(text, null);
    }

    /**
     * Starts a turn the user did not type. The error pane composes its own
     * question — the failure, the source around it and the approach chosen —
     * and hands it over whole; {@code display} is the shorter version that
     * appears in the bubble. The reply joins the conversation like any other,
     * so the user can carry straight on asking about it.
     */
    public void ask(String display, List<LLMClient.ChatMessage> messages) {
        if (running) { enqueue(display, () -> ask(display, messages)); return; }
        appendUserBubble(display);
        streamReply(() -> messages, EditorContextProvider.getActive(project), true);
    }

    // ── Context bar ───────────────────────────────────────────────────────────

    private void refreshContextBar() {
        EditorContextProvider.EditorContext ctx = EditorContextProvider.getActive(project);
        if (ctx.fileName.isEmpty()) {
            contextLabel.setText("  No file open");
        } else {
            String sel = ctx.hasSelection
                ? " · " + countLines(ctx.selectedText) + " line(s) selected"
                : "";
            contextLabel.setText("  📄 " + ctx.fileName + " (" + ctx.language + ")" + sel);
        }
    }

    private void toggleContext() {
        includeContext = !includeContext;
        contextBtn.setText(includeContext ? "⊞ Context ON" : "⊟ Context OFF");
        contextBtn.setForeground(includeContext ? new Color(0, 120, 0) : Color.GRAY);
    }

    // ── Send logic ────────────────────────────────────────────────────────────

    /**
     * Enter while idle sends. While a reply is coming, an empty box stops it;
     * text steers a running agent, or waits in the queue — always the queue
     * with Ctrl/Cmd+Enter.
     */
    private void onEnter(boolean queue) {
        String raw = inputArea.getText().trim();
        if (!running) { send(); return; }
        if (raw.isEmpty()) { cancelled.set(true); return; }
        inputArea.setText("");
        if (agentRunning && !queue) {
            steering.add(raw);
            appendUserBubble(raw + "\n\n[while it works]");
            return;
        }
        enqueue(raw, () -> submit(raw));
    }

    private void enqueue(String label, Runnable start) {
        queued.add(new Queued(label, start));
        renderQueue();
    }

    private void renderQueue() {
        queuePanel.removeAll();
        for (Queued q : queued) {
            JPanel row = new JPanel(new BorderLayout(6, 0));
            String text = q.label().replace('\n', ' ');
            JLabel label = new JLabel("Queued: " + (text.length() > 80 ? text.substring(0, 80) + "…" : text));
            label.setToolTipText(q.label());
            label.setForeground(Color.GRAY);
            row.add(label, BorderLayout.CENTER);
            row.add(linkButton("✕", "Take it back out of the queue", () -> { queued.remove(q); renderQueue(); }), BorderLayout.EAST);
            queuePanel.add(row);
        }
        queuePanel.setVisible(!queued.isEmpty());
        queuePanel.revalidate();
        queuePanel.repaint();
    }

    private void startQueued() {
        if (running || queued.isEmpty()) return;
        Queued next = queued.poll();
        renderQueue();
        next.start().run();
    }

    private void send() {
        String raw = inputArea.getText().trim();
        if (raw.isEmpty() || running) return;
        inputArea.setText("");
        submit(raw);
    }

    private void submit(String raw) {
        if (raw.isEmpty() || running) return;

        // Capture editor context at send time
        EditorContextProvider.EditorContext ctx = includeContext
            ? EditorContextProvider.getActive(project)
            : EditorContextProvider.EditorContext.EMPTY;

        ChatReferences.Parsed parsed = ChatReferences.parse(raw);

        // ── Agent ──────────────────────────────────────────────────────────────
        boolean agentCommand = "agent".equals(parsed.command());
        if (agentCommand || (parsed.command() == null && "Agent".equals(modeBox.getSelectedItem()))) {
            if (parsed.text().isEmpty()) {
                appendSystemMessage("Give the agent a task: /agent add input validation to the signup form");
                return;
            }
            runAgentTask(raw, parsed, ctx);
            return;
        }

        // ── Slash command dispatch ─────────────────────────────────────────────
        String question = parsed.text();
        if (parsed.command() != null) {
            question = handleSlashCommand(raw, parsed, ctx);
            if (question == null) return;
        }

        // ── Normal chat with context ───────────────────────────────────────────
        String userDisplay = raw;
        String contextBlock;

        if (ctx.hasSelection) {
            userDisplay = raw + "\n\n[Context: " + ctx.fileName + " · " + countLines(ctx.selectedText) + " lines selected]";
            contextBlock = "Selected code in " + ctx.fileName + " (" + ctx.language + "):\n```" +
                ctx.language + "\n" + ctx.selectedText + "\n```";
        } else if (!ctx.surroundingContext.isEmpty()) {
            contextBlock = "File: " + ctx.fileName + " (" + ctx.language + ")\nContext:\n```" +
                ctx.language + "\n" + ctx.surroundingContext + "\n```";
        } else {
            contextBlock = "";
        }

        appendUserBubble(userDisplay, raw);

        // Whatever the references need from the editor is read now, on the EDT;
        // the slow parts — files, git, the index — are read in the background.
        List<ChatReferences.Reference> refs = parsed.references();
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        final String finalQuestion = question;
        final EditorContextProvider.EditorContext capturedCtx = ctx;

        streamReply(() -> {
            List<ChatReferences.Attachment> attachments = resolve(refs, finalQuestion, capturedCtx, editor);
            if (!attachments.isEmpty()) {
                String used = String.join(" · ", attachments.stream().map(ChatReferences.Attachment::label).toList());
                ApplicationManager.getApplication().invokeLater(() ->
                    appendSystemMessage("Used " + attachments.size() + " reference" + (attachments.size() == 1 ? "" : "s") + ": " + used));
            }
            StringBuilder forLLM = new StringBuilder(finalQuestion);
            if (!contextBlock.isEmpty()) forLLM.append("\n\n").append(contextBlock);
            String rendered = ChatReferences.render(attachments);
            if (!rendered.isEmpty()) forLLM.append("\n\n").append(rendered);
            return buildMessages(forLLM.toString());
        }, capturedCtx, true);
    }

    /**
     * Runs a request and streams the reply into a bubble that grows as it is
     * written; the finished reply is then re-rendered with its code proposals.
     * {@code remember} records the question and the reply in the conversation.
     */
    private void streamReply(Callable<List<LLMClient.ChatMessage>> request,
                             EditorContextProvider.EditorContext ctx, boolean remember) {
        String relPath = activeRelativePath();
        JLabel thinking = appendThinkingBubble();
        setRunning(true);

        StringBuffer streamed = new StringBuffer();
        AtomicBoolean updateQueued = new AtomicBoolean(false);
        Component[] live = { null };
        int started = conversation.get();
        LLMClient.ChatMessage[] asked = { null };

        BG.submit(() -> {
            try {
                List<LLMClient.ChatMessage> msgs = CustomInstructions.withInstructions(request.call(),
                    CustomInstructions.forFile(project.getBasePath(), relPath));
                if (remember && conversation.get() == started) {
                    asked[0] = msgs.get(msgs.size() - 1);
                    history.add(asked[0]);
                }

                String resp = LLMClient.chatStream(msgs, delta -> {
                    streamed.append(delta);
                    if (updateQueued.compareAndSet(false, true)) {
                        ApplicationManager.getApplication().invokeLater(() -> {
                            updateQueued.set(false);
                            if (!running || conversation.get() != started) return;
                            removeThinkingBubble(thinking);
                            live[0] = replaceLive(live[0], streamed.toString());
                        });
                    }
                }, cancelled::get);

                boolean stopped = cancelled.get();
                boolean answered = resp != null && !resp.isBlank();
                if (!answered) resp = stopped ? "" : "(No response — check provider settings)";
                if (asked[0] != null && conversation.get() == started) {
                    if (answered) history.add(new LLMClient.ChatMessage("assistant", resp));
                    else dropUnanswered(asked[0]);
                }
                final String finalResp = resp;
                ApplicationManager.getApplication().invokeLater(() -> {
                    setRunning(false);
                    // A conversation cleared while this was streaming has moved on without it.
                    if (conversation.get() != started) return;
                    removeThinkingBubble(thinking);
                    removeLive(live[0]);
                    if (!finalResp.isEmpty()) appendAssistantMessage(finalResp, ctx);
                    if (stopped) appendSystemMessage("Stopped.");
                });
            } catch (Exception ex) {
                if (asked[0] != null) dropUnanswered(asked[0]);
                final String err = "Error: " + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                ApplicationManager.getApplication().invokeLater(() -> {
                    setRunning(false);
                    if (conversation.get() != started) return;
                    removeThinkingBubble(thinking);
                    removeLive(live[0]);
                    appendErrorBubble(err);
                });
            }
        });
    }

    /**
     * A question that got no answer is taken back out of the history, so the
     * next request does not carry two user turns in a row.
     */
    private void dropUnanswered(LLMClient.ChatMessage asked) {
        int last = history.size() - 1;
        if (last >= 0 && history.get(last) == asked) history.remove(last);
    }

    private void setRunning(boolean value) {
        running = value;
        if (value) cancelled.set(false);
        else agentRunning = false;
        sendBtn.setText(value ? "Stop ■" : "Send ↵");
        sendBtn.setEnabled(true);
        String queueKey = (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac") ? "Cmd" : "Ctrl") + "+Enter";
        inputArea.setToolTipText(!value ? null : agentRunning
            ? "Enter steers the agent now · " + queueKey + " queues for after it finishes"
            : "Enter queues a follow-up for when this reply is done");
        // Let whatever finished the last request settle before the next one starts.
        if (!value && !queued.isEmpty()) SwingUtilities.invokeLater(this::startQueued);
    }

    /** Swaps the streaming bubble for one holding the text so far, in the same place. */
    private Component replaceLive(Component previous, String text) {
        Component next = makeBubble(text, "ASSISTANT", COL_ASST_BG, COL_ASST_FG, FlowLayout.LEFT);
        int at = previous == null ? -1 : indexOf(previous);
        if (at < 0) {
            addMessage(next);
        } else {
            messagesPanel.remove(at);
            messagesPanel.add(next, at);
            messagesPanel.revalidate();
            JScrollBar sb = scrollPane.getVerticalScrollBar();
            if (sb.getValue() + sb.getVisibleAmount() >= sb.getMaximum() - 60) {
                SwingUtilities.invokeLater(() -> sb.setValue(sb.getMaximum()));
            }
        }
        return next;
    }

    private void removeLive(Component live) {
        int at = live == null ? -1 : indexOf(live);
        if (at < 0) return;
        messagesPanel.remove(at);
        // and the spacer addMessage put after it
        if (at < messagesPanel.getComponentCount()) messagesPanel.remove(at);
        messagesPanel.revalidate();
        messagesPanel.repaint();
    }

    private int indexOf(Component c) {
        Component[] all = messagesPanel.getComponents();
        for (int i = 0; i < all.length; i++) if (all[i] == c) return i;
        return -1;
    }

    // ── Agent ─────────────────────────────────────────────────────────────────

    /** One model turn of an agent run: the bubble its text streams into. */
    private final class Turn {
        final AtomicReference<String> text = new AtomicReference<>("");
        final AtomicBoolean queued = new AtomicBoolean(false);
        Component live;

        void show(String latest) {
            text.set(latest);
            if (!queued.compareAndSet(false, true)) return;
            ApplicationManager.getApplication().invokeLater(() -> {
                queued.set(false);
                String now = text.get();
                if (now.isBlank()) return;
                live = replaceLive(live, now);
            });
        }
    }

    private String environment() {
        String os = System.getProperty("os.name", "");
        StringBuilder env = new StringBuilder()
            .append("Operating system: ").append(os).append(" ").append(System.getProperty("os.version", "")).append(".\n")
            .append("Shell: ").append(os.toLowerCase(Locale.ROOT).contains("win") ? "cmd.exe" : System.getenv().getOrDefault("SHELL", "/bin/sh")).append(".\n")
            .append("Workspace root: ").append(project.getBasePath()).append(". All paths are relative to it.");
        String active = activeRelativePath();
        if (active != null) env.append("\nThe user has ").append(active).append(" open.");
        ProjectIndexService index = ProjectIndexService.getInstance(project);
        if (index.isReady()) env.append("\n\n").append(index.renderDigest());
        return env.toString();
    }

    private WorkspaceTools.Decision confirmCommand(String command) {
        Map<String, Boolean> rules = CommandApproval.parseRules(LLMCopilotSettings.getInstance().getAgentAutoApprove());
        CommandApproval.Verdict verdict = CommandApproval.judge(command, rules);
        if (verdict == CommandApproval.Verdict.DENY) return WorkspaceTools.Decision.BLOCKED;
        if (verdict == CommandApproval.Verdict.ALLOW || allowedCommands.contains(command)
                || projectCommands().contains(command)) {
            return WorkspaceTools.Decision.RUN;
        }
        int[] choice = { 3 };
        ApplicationManager.getApplication().invokeAndWait(() -> choice[0] = Messages.showDialog(project,
            "The agent wants to run:\n\n" + command, "Run Command?",
            new String[] { "Run", "Allow This Session", "Always in This Project", "Skip" }, 0, Messages.getQuestionIcon()));
        if (choice[0] == 1) allowedCommands.add(command);
        if (choice[0] == 2) allowInProject(command);
        return choice[0] >= 0 && choice[0] <= 2 ? WorkspaceTools.Decision.RUN : WorkspaceTools.Decision.SKIP;
    }

    private static final String PROJECT_COMMANDS_KEY = "llmCopilot.agent.allowedCommands";

    private List<String> projectCommands() {
        return projectCommands(project);
    }

    private static List<String> projectCommands(Project project) {
        String saved = PropertiesComponent.getInstance(project).getValue(PROJECT_COMMANDS_KEY, "");
        return saved.isEmpty() ? List.of() : List.of(saved.split("\n"));
    }

    private void allowInProject(String command) {
        List<String> list = new ArrayList<>(projectCommands());
        if (list.contains(command)) return;
        list.add(command);
        PropertiesComponent.getInstance(project).setValue(PROJECT_COMMANDS_KEY, String.join("\n", list));
    }

    /** Drop every command allowed from the chat, this session's and this project's; returns how many there were. */
    public static int forgetAllowedCommands(Project project) {
        Set<String> all = new HashSet<>(projectCommands(project));
        LLMChatPanel panel = getInstance(project);
        if (panel != null) {
            all.addAll(panel.allowedCommands);
            panel.allowedCommands.clear();
        }
        PropertiesComponent.getInstance(project).unsetValue(PROJECT_COMMANDS_KEY);
        return all.size();
    }

    private void runAgentTask(String raw, ChatReferences.Parsed parsed, EditorContextProvider.EditorContext ctx) {
        if (project.getBasePath() == null) {
            appendErrorBubble("The agent needs a project directory to work in.");
            return;
        }
        appendUserBubble(raw, raw);
        JLabel thinking = appendThinkingBubble();
        agentRunning = true;
        steering.clear();
        setRunning(true);
        int started = conversation.get();
        List<String> steered = new CopyOnWriteArrayList<>();
        List<JLabel> stepLines = new ArrayList<>();

        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        String relPath = activeRelativePath();
        String environment = environment();
        LLMCopilotSettings settings = LLMCopilotSettings.getInstance();
        WorkspaceTools tools = new WorkspaceTools(project, this::confirmCommand, settings.getAgentCommandTimeoutSeconds());
        List<ChatReferences.Reference> refs = new ArrayList<>(parsed.references());
        if (ctx.hasSelection && refs.stream().noneMatch(r -> r.kind() == ChatReferences.Kind.SELECTION)) {
            refs.add(0, ChatReferences.Reference.of(ChatReferences.Kind.SELECTION));
        }
        List<LLMClient.ChatMessage> earlier = new ArrayList<>(history.subList(Math.max(0, history.size() - 6), history.size()));

        BG.submit(() -> {
            AtomicReference<Turn> turn = new AtomicReference<>(new Turn());
            AgentSession.Observer observer = new AgentSession.Observer() {
                @Override public void turnStarted(int step) {
                    turn.set(new Turn());
                    ApplicationManager.getApplication().invokeLater(() -> removeThinkingBubble(thinking));
                }
                @Override public void turnText(String text) {
                    if (conversation.get() == started) turn.get().show(text);
                }
                @Override public void toolStarted(AgentProtocol.ToolCall call) { }
                @Override public void toolFinished(AgentProtocol.ToolCall call, AgentSession.Outcome outcome) {
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (conversation.get() != started) return;
                        stepLines.add(appendStepLine((outcome.ok() ? "✓ " : "✗ ") + outcome.summary(), outcome.ok()));
                    });
                }
            };

            AgentSession.Result result;
            String task;
            String asked = parsed.text();
            try {
                List<ChatReferences.Attachment> attachments = resolve(refs, parsed.text(), ctx, editor);
                String rendered = ChatReferences.render(attachments);
                StringBuilder full = new StringBuilder();
                if (!earlier.isEmpty()) {
                    full.append("Earlier in this conversation:\n");
                    for (LLMClient.ChatMessage m : earlier) {
                        String content = m.content().length() > 1500 ? m.content().substring(0, 1500) : m.content();
                        full.append("user".equals(m.role()) ? "User: " : "Assistant: ").append(content).append("\n\n");
                    }
                    full.append("The task:\n");
                }
                if (!rendered.isEmpty()) asked += "\n\n" + rendered;
                full.append(asked);
                task = full.toString();

                String instructions = CustomInstructions.forFile(project.getBasePath(), relPath);
                result = AgentSession.run(task,
                    (msgs, onDelta, cancel) -> LLMClient.chatStream(CustomInstructions.withInstructions(msgs, instructions), onDelta, cancel, 4096),
                    tools, observer,
                    new AgentSession.Options(settings.getAgentMaxSteps(), 60_000, environment, () -> {
                        if (conversation.get() != started) return List.of();
                        List<String> taken;
                        synchronized (steering) {
                            taken = new ArrayList<>(steering);
                            steering.clear();
                        }
                        steered.addAll(taken);
                        return taken;
                    }),
                    cancelled::get);
            } catch (Exception ex) {
                result = new AgentSession.Result(AgentSession.Status.ERROR,
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 0);
            }

            AgentSession.Result finalResult = result;
            String summary = switch (result.status()) {
                case ERROR -> "The run failed: " + result.summary();
                case STOPPED -> "Stopped.";
                default -> result.summary();
            };
            // The task as asked, not with the earlier conversation folded in, or every run would repeat it.
            if (conversation.get() == started) {
                if (!steered.isEmpty()) {
                    StringBuilder added = new StringBuilder(asked).append("\n\nAdded while it worked:");
                    for (String s : steered) added.append("\n- ").append(s);
                    asked = added.toString();
                }
                history.add(new LLMClient.ChatMessage("user", asked));
                history.add(new LLMClient.ChatMessage("assistant", summary.isEmpty() ? "(no summary)" : summary));
            }

            ApplicationManager.getApplication().invokeLater(() -> {
                setRunning(false);
                if (conversation.get() != started) return;
                removeThinkingBubble(thinking);
                if (finalResult.status() != AgentSession.Status.DONE && !summary.isEmpty()) {
                    if (finalResult.status() == AgentSession.Status.ERROR) appendErrorBubble(summary);
                    else appendSystemMessage(summary);
                }
                if (!tools.originals().isEmpty()) addMessage(changesPanel(tools));
                String steps = finalResult.steps() + " step" + (finalResult.steps() == 1 ? "" : "s");
                if (stepLines.isEmpty()) appendStepLine(steps, true);
                else foldSteps(stepLines, steps);
            });
        });
    }

    private JLabel appendStepLine(String text, boolean ok) {
        JLabel label = new JLabel("  " + text);
        label.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        label.setForeground(ok ? Color.GRAY : COL_ERR_FG);
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        addMessage(label);
        return label;
    }

    /** Once a run is over its tool calls fold into one line, which opens them again. */
    private void foldSteps(List<JLabel> lines, String steps) {
        long failed = lines.stream().filter(l -> l.getForeground().equals(COL_ERR_FG)).count();
        String title = steps + " · " + lines.size() + " tool call" + (lines.size() == 1 ? "" : "s")
            + (failed > 0 ? " (" + failed + " failed)" : "");
        // Each line and the spacer addMessage put after it.
        List<Component> folded = new ArrayList<>();
        for (JLabel line : lines) {
            int at = indexOf(line);
            if (at < 0) continue;
            folded.add(line);
            if (at + 1 < messagesPanel.getComponentCount()) folded.add(messagesPanel.getComponent(at + 1));
        }
        JButton toggle = linkButton("▸ " + title, "Show the tool calls", () -> { });
        toggle.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        toggle.setForeground(Color.GRAY);
        toggle.addActionListener(e -> {
            boolean open = !folded.get(0).isVisible();
            for (Component c : folded) c.setVisible(open);
            toggle.setText((open ? "▾ " : "▸ ") + title);
            toggle.setToolTipText(open ? "Hide the tool calls" : "Show the tool calls");
            messagesPanel.revalidate();
            messagesPanel.repaint();
        });
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        row.setOpaque(false);
        row.add(toggle);
        int first = folded.isEmpty() ? -1 : indexOf(folded.get(0));
        for (Component c : folded) c.setVisible(false);
        if (first < 0) { addMessage(row); return; }
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
        messagesPanel.add(row, first);
        messagesPanel.add(Box.createVerticalStrut(6), first + 1);
        messagesPanel.revalidate();
        messagesPanel.repaint();
    }

    /** The files an agent run touched, each with a diff, and a way to put them all back. */
    private JPanel changesPanel(WorkspaceTools tools) {
        Map<String, String> originals = new LinkedHashMap<>(tools.originals());
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(200, 200, 200), 1, true), JBUI.Borders.empty(6, 8)));
        panel.setBackground(COL_ASST_BG);

        JLabel title = new JLabel(originals.size() + " file" + (originals.size() == 1 ? "" : "s") + " changed");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 12f));
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(title);

        List<JButton> buttons = new ArrayList<>();
        for (Map.Entry<String, String> e : originals.entrySet()) {
            JPanel row = new JPanel(new BorderLayout(6, 0));
            row.setOpaque(false);
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            JLabel name = new JLabel(e.getKey() + (e.getValue() == null ? " (new)" : ""));
            name.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            JButton diff = new JButton("Diff");
            diff.addActionListener(a -> showAgentDiff(tools, e.getKey(), e.getValue()));
            buttons.add(diff);
            row.add(name, BorderLayout.CENTER);
            row.add(diff, BorderLayout.EAST);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
            panel.add(row);
        }

        JButton undo = new JButton("Undo all");
        undo.setAlignmentX(Component.LEFT_ALIGNMENT);
        undo.addActionListener(a -> {
            if (Messages.showYesNoDialog(project, "Put every file this agent run changed back the way it was?",
                    "Undo Agent Changes", "Undo All", "Cancel", Messages.getWarningIcon()) != Messages.YES) return;
            int restored = tools.undoAll();
            for (JButton b : buttons) b.setEnabled(false);
            undo.setEnabled(false);
            undo.setText("Undone — " + restored + " file" + (restored == 1 ? "" : "s") + " restored");
        });
        panel.add(Box.createVerticalStrut(4));
        panel.add(undo);
        return panel;
    }

    private void showAgentDiff(WorkspaceTools tools, String rel, String original) {
        VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(tools.root().resolve(rel));
        DiffContentFactory factory = DiffContentFactory.getInstance();
        var before = factory.create(original == null ? "" : original);
        var after = vf != null ? factory.create(project, vf) : factory.create("(deleted)");
        DiffManager.getInstance().showDiff(project,
            new SimpleDiffRequest(rel + " (agent changes)", before, after, "Before", "After"));
    }

    // ── References ────────────────────────────────────────────────────────────

    private List<ChatReferences.Attachment> resolve(List<ChatReferences.Reference> refs, String question,
                                                    EditorContextProvider.EditorContext ctx, Editor editor) {
        List<ChatReferences.Attachment> out = new ArrayList<>();
        for (ChatReferences.Reference ref : refs) {
            try {
                ChatReferences.Attachment a = resolveOne(ref, question, ctx, editor);
                if (a == null) continue;
                String content = a.content().length() > ATTACHMENT_BUDGET
                    ? a.content().substring(0, ATTACHMENT_BUDGET) + "\n… (truncated)" : a.content();
                out.add(new ChatReferences.Attachment(a.label(), a.language(), content));
            } catch (Exception ex) {
                String what = ref.kind().name().toLowerCase(Locale.ROOT) + (ref.arg() != null ? " " + ref.arg() : "");
                ApplicationManager.getApplication().invokeLater(() ->
                    appendSystemMessage("Could not attach " + what + ": " + ex.getMessage()));
            }
        }
        return out;
    }

    private ChatReferences.Attachment resolveOne(ChatReferences.Reference ref, String question,
                                                 EditorContextProvider.EditorContext ctx, Editor editor) throws Exception {
        String base = project.getBasePath();
        switch (ref.kind()) {
            case SELECTION -> {
                EditorContextProvider.EditorContext active = ctx.hasSelection ? ctx
                    : ReadAction.compute(() -> EditorContextProvider.getActive(project));
                if (!active.hasSelection) return null;
                return new ChatReferences.Attachment("Selection — " + active.fileName, active.language, active.selectedText);
            }
            case FILE -> {
                VirtualFile vf = findFile(ref.arg());
                if (vf == null) throw new Exception("no such file in the project");
                String text = ReadAction.compute(() -> {
                    var doc = FileDocumentManager.getInstance().getDocument(vf);
                    return doc != null ? doc.getText() : new String(vf.contentsToByteArray(), vf.getCharset());
                });
                String ext = vf.getExtension() != null ? vf.getExtension() : "";
                return new ChatReferences.Attachment("File — " + relative(vf), ext, text);
            }
            case CODEBASE -> {
                ProjectIndexService index = ProjectIndexService.getInstance(project);
                if (!index.isReady()) throw new Exception("the project index is not built yet");
                String found = index.renderSearch(ChatReferences.searchTerms(question), 4000);
                String digest = index.renderDigest();
                return new ChatReferences.Attachment("Codebase — matching declarations", "",
                    digest + (found.isEmpty() ? "" : "\n\n" + found));
            }
            case PROBLEMS -> {
                if (editor == null) return null;
                List<ProblemsAtCaret.Problem> problems = ReadAction.compute(() -> ProblemsAtCaret.inFile(project, editor.getDocument()));
                StringBuilder text = new StringBuilder();
                for (ProblemsAtCaret.Problem p : problems) text.append(p.describe()).append('\n');
                return new ChatReferences.Attachment("Problems — " + ctx.fileName, "text",
                    text.length() == 0 ? "No problems reported." : text.toString());
            }
            case CHANGES -> {
                if (base == null) return null;
                String root = Git.run(base, "rev-parse", "--show-toplevel").trim();
                String diff = Git.uncommittedDiff(root);
                return new ChatReferences.Attachment("Uncommitted changes", "diff", diff.isBlank() ? "No uncommitted changes." : diff);
            }
            case TERMINAL_LAST_COMMAND -> {
                CapturedError last = ErrorCaptureService.getInstance(project).latest();
                if (last == null) throw new Exception("nothing has failed in a run, debug or terminal console yet");
                return new ChatReferences.Attachment("Last failure — " + last.origin(), "text", last.text());
            }
        }
        return null;
    }

    private VirtualFile findFile(String spec) {
        if (spec == null || spec.isEmpty()) return null;
        String base = project.getBasePath();
        java.nio.file.Path path = java.nio.file.Path.of(spec);
        if (!path.isAbsolute() && base != null) path = java.nio.file.Path.of(base).resolve(spec);
        VirtualFile direct = LocalFileSystem.getInstance().findFileByNioFile(path.normalize());
        if (direct != null) return direct;
        String name = spec.substring(spec.lastIndexOf('/') + 1);
        return ReadAction.compute(() -> {
            for (VirtualFile vf : FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.projectScope(project))) {
                if (vf.getPath().endsWith(spec.replaceFirst("^\\./", ""))) return vf;
            }
            return null;
        });
    }

    private String relative(VirtualFile vf) {
        String base = project.getBasePath();
        String path = vf.getPath();
        return base != null && path.startsWith(base + "/") ? path.substring(base.length() + 1) : vf.getName();
    }

    private String activeRelativePath() {
        VirtualFile[] open = FileEditorManager.getInstance(project).getSelectedFiles();
        return open.length > 0 ? relative(open[0]) : null;
    }

    // ── Slash command handler ─────────────────────────────────────────────────

    /** Commands answered as an ordinary chat turn, with these words in front of the question. */
    private static final Map<String, String> CHAT_COMMANDS = Map.of(
        "optimize", "Improve the performance of this code without changing its behaviour. Show the new code and explain the gain.",
        "new", "Lay out the files needed for what follows. For each one give its path as a heading and its full contents in a fenced block.");

    /**
     * Handles a slash command. Returns null when the command has been dealt with
     * here, or the question to send as an ordinary chat turn — for the chat
     * commands, the repository's prompt files, and anything unrecognised.
     */
    private String handleSlashCommand(String raw, ChatReferences.Parsed parsed, EditorContextProvider.EditorContext ctx) {
        String   cmd     = parsed.command();
        String   arg     = parsed.text();
        String   code    = ctx.hasSelection ? ctx.selectedText : ctx.surroundingContext;
        String   lang    = ctx.language.isBlank() ? "text" : ctx.language;

        if (cmd.equals("clear")) {
            clearAll();
            return null;
        }

        if (cmd.equals("help")) {
            promptFiles = PromptFiles.load(project.getBasePath());
            StringBuilder help = new StringBuilder(
                "Available commands:\n" +
                "/fix           — fix bugs in selected code\n" +
                "/explain       — explain selected code\n" +
                "/refactor <instruction>  — refactor with instruction\n" +
                "/test [framework]        — generate unit tests\n" +
                "/doc           — generate doc comment\n" +
                "/optimize      — make the selected code faster or leaner\n" +
                "/new <what>    — sketch the files for something new\n" +
                "/agent <task>  — hand a task to the agent: it reads, edits and runs commands\n" +
                "/commit        — generate commit message from git diff\n" +
                "/clear         — start a new conversation\n" +
                "/help          — show this message");
            if (!promptFiles.isEmpty()) {
                help.append("\n\nFrom .github/prompts:");
                for (PromptFiles.PromptFile p : promptFiles) help.append("\n/").append(p.name()).append(" — ").append(p.description());
            }
            help.append("\n\nReferences, anywhere in a message:\n" +
                "#file:path — attach a file\n#selection — attach the selection\n" +
                "#codebase — search the project index for what the question is about\n" +
                "#problems — the errors and warnings in the active file\n" +
                "#changes — the uncommitted git diff\n" +
                "#terminalLastCommand — the last failure from a run, debug or terminal console");
            appendSystemMessage(help.toString());
            return null;
        }

        if (CHAT_COMMANDS.containsKey(cmd)) {
            String prompt = CHAT_COMMANDS.get(cmd);
            return arg.isEmpty() ? prompt : prompt + "\n\n" + arg;
        }

        if (!Set.of("fix", "explain", "refactor", "test", "tests", "doc", "commit").contains(cmd)) {
            promptFiles = PromptFiles.load(project.getBasePath());
            for (PromptFiles.PromptFile p : promptFiles) {
                if (!p.name().equals(cmd)) continue;
                String file = activeRelativePath();
                return PromptFiles.expand(p.body(), new PromptFiles.Variables(
                    ctx.selectedText, file != null ? file : "",
                    project.getBasePath() != null ? project.getBasePath() : "", arg));
            }
            return raw;
        }

        if (code.isBlank() && !cmd.equals("commit")) {
            appendErrorBubble("/" + cmd + " requires a selected code snippet. Select some code first.");
            return null;
        }

        appendUserBubble("/" + cmd + (arg.isEmpty() ? "" : " " + arg), raw);
        boolean isCodeResp = !cmd.equals("explain") && !cmd.equals("commit");

        streamReply(() -> switch (cmd) {
            case "fix"      -> PromptBuilder.fix(code, lang);
            case "explain"  -> PromptBuilder.explain(code, lang);
            case "refactor" -> arg.isEmpty()
                ? PromptBuilder.refactor(code, lang, "improve code quality and readability")
                : PromptBuilder.refactor(code, lang, arg);
            case "test", "tests" -> PromptBuilder.generateTests(code, lang, testFramework(arg));
            case "doc"      -> PromptBuilder.generateDocComment(code, lang);
            default         -> PromptBuilder.commitMessage(getGitDiff());
        }, isCodeResp ? ctx : null, false);
        return null;
    }

    // ── Message rendering ─────────────────────────────────────────────────────

    private static String testFramework(String asked) {
        if (!asked.isEmpty()) return asked;
        String configured = LLMCopilotSettings.getInstance().getTestFramework();
        return configured == null || configured.isBlank() ? null : configured;
    }

    private void appendUserBubble(String text) {
        appendUserBubble(text, null);
    }

    /**
     * A question in the conversation. With {@code raw} — what the user typed —
     * it can also be edited: Edit puts it back in the input box and drops it and
     * everything after it, the history included.
     */
    private void appendUserBubble(String text, String raw) {
        int mark = history.size();
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        actions.setOpaque(false);
        JPanel[] bubble = { null };
        actions.add(linkButton("Copy", "Copy this message", () ->
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new java.awt.datatransfer.StringSelection(raw != null ? raw : text), null)));
        if (raw != null) {
            actions.add(linkButton("Edit", "Edit and send again — the replies after it are removed", () -> {
                if (!running) rewindTo(bubble[0], mark, raw);
            }));
        }
        bubble[0] = makeBubble(text, "YOU", COL_USER_BG, COL_USER_FG, FlowLayout.RIGHT, actions);
        bubble[0].putClientProperty(QUESTION, Boolean.TRUE);
        addMessage(bubble[0]);
    }

    private static final String QUESTION = "llmCopilot.question";

    private static JButton linkButton(String text, String tooltip, Runnable action) {
        JButton b = new JButton(text);
        b.setToolTipText(tooltip);
        b.setBorderPainted(false);
        b.setContentAreaFilled(false);
        b.setFocusPainted(false);
        b.setMargin(JBUI.emptyInsets());
        b.setFont(b.getFont().deriveFont(9f));
        b.setForeground(new Color(40, 90, 180));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.addActionListener(e -> action.run());
        return b;
    }

    private void rewindTo(Component bubble, int mark, String raw) {
        int at = indexOf(bubble);
        if (at < 0) return;
        conversation.incrementAndGet();
        while (history.size() > mark) history.remove(history.size() - 1);
        while (messagesPanel.getComponentCount() > at) messagesPanel.remove(at);
        messagesPanel.revalidate();
        messagesPanel.repaint();
        inputArea.setText(raw);
        inputArea.requestFocusInWindow();
    }

    /** Scrolls to the question above or below the top of the view. */
    private void jumpTurn(int direction) {
        int top = scrollPane.getViewport().getViewPosition().y;
        Component target = null;
        for (Component c : messagesPanel.getComponents()) {
            if (!(c instanceof JComponent j) || j.getClientProperty(QUESTION) == null) continue;
            if (direction < 0 && c.getY() < top - 4) target = c;
            if (direction > 0 && c.getY() > top + 4) { target = c; break; }
        }
        if (target != null) scrollPane.getVerticalScrollBar().setValue(target.getY());
    }

    private void appendSystemMessage(String text) {
        JPanel bubble = makeBubble(text, "SYSTEM", COL_SYS_BG, COL_SYS_FG, FlowLayout.LEFT);
        addMessage(bubble);
    }

    private void appendErrorBubble(String text) {
        JPanel bubble = makeBubble(text, "ERROR", COL_ERR_BG, COL_ERR_FG, FlowLayout.LEFT);
        addMessage(bubble);
    }

    private JLabel appendThinkingBubble() {
        JLabel label = new JLabel("  ● Thinking…");
        label.setForeground(Color.GRAY);
        label.setFont(label.getFont().deriveFont(Font.ITALIC, 12f));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        addMessage(label);
        return label;
    }

    private void removeThinkingBubble(JLabel label) {
        messagesPanel.remove(label);
        messagesPanel.revalidate();
    }

    /**
     * Renders an assistant reply as one bubble per section, per
     * {@link AssistantMessageParser}. With an editor context in hand each code block
     * becomes a CodeProposalPanel carrying Accept/Discard; without one it is shown
     * read-only, since there is no target to apply it to.
     */
    private void appendAssistantMessage(String text, EditorContextProvider.EditorContext ctx) {
        List<AssistantMessageParser.Segment> segments = AssistantMessageParser.parse(text);

        for (int i = 0; i < segments.size(); i++) {
            AssistantMessageParser.Segment seg = segments.get(i);

            if (!seg.isCode()) {
                // Only a reply that opens with prose carries the ASSISTANT header.
                addMessage(makeBubble(seg.text(), i == 0 ? "ASSISTANT" : "",
                    COL_ASST_BG, COL_ASST_FG, FlowLayout.LEFT));
                continue;
            }

            String blockLang = seg.language().isBlank()
                ? (ctx != null ? ctx.language : "text")
                : seg.language();

            if (ctx == null) {
                // No editor context — plain code display, nothing to apply it to.
                addMessage(makeCodeBlock(seg.text(), blockLang));
                continue;
            }

            final EditorContextProvider.EditorContext capturedCtx = ctx;
            CodeProposalPanel proposal = new CodeProposalPanel(
                project, seg.text(), blockLang, ctx,
                accepted -> {
                    EditorContextProvider.applyToEditor(project, accepted, capturedCtx);
                    appendSystemMessage("✓ Code applied to " + capturedCtx.fileName);
                },
                () -> appendSystemMessage("Discarded.")
            );
            proposal.setAlignmentX(Component.LEFT_ALIGNMENT);
            proposal.setMaximumSize(new Dimension(Integer.MAX_VALUE, proposal.getPreferredSize().height));
            addMessage(proposal);
        }
    }

    // ── Bubble factory ────────────────────────────────────────────────────────

    private JPanel makeBubble(String text, String label, Color bg, Color fg, int align) {
        return makeBubble(text, label, bg, fg, align, null);
    }

    private JPanel makeBubble(String text, String label, Color bg, Color fg, int align, JComponent actions) {
        JTextPane body = new JTextPane();

        MessageBubble inner = new MessageBubble(body);
        inner.setBackground(bg);
        inner.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(bg.darker(), 1, true),
            JBUI.Borders.empty(6, 10)));

        if (!label.isEmpty()) {
            LocalDateTime now = LocalDateTime.now();
            JLabel lbl = new JLabel(label + "  ·  " + now.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)));
            lbl.setToolTipText(now.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)));
            lbl.setFont(lbl.getFont().deriveFont(Font.BOLD, 9f));
            lbl.setForeground(fg.darker());
            if (actions == null) {
                inner.add(lbl, BorderLayout.NORTH);
            } else {
                JPanel header = new JPanel(new BorderLayout(8, 0));
                header.setOpaque(false);
                header.add(lbl, BorderLayout.WEST);
                header.add(actions, BorderLayout.EAST);
                inner.add(header, BorderLayout.NORTH);
            }
        }

        body.setEditable(false);
        body.setOpaque(false);
        body.setForeground(fg);
        body.setFont(UIManager.getFont("Label.font").deriveFont(13f));

        // Render inline code `…` in monospace
        StyledDocument doc = body.getStyledDocument();
        Style normal = doc.addStyle("n", null);
        StyleConstants.setFontFamily(normal, Font.SANS_SERIF);
        StyleConstants.setFontSize(normal, 13);
        StyleConstants.setForeground(normal, fg);

        Style mono = doc.addStyle("m", normal);
        StyleConstants.setFontFamily(mono, Font.MONOSPACED);
        StyleConstants.setBackground(mono, new Color(220, 220, 220));
        StyleConstants.setFontSize(mono, 12);

        renderInlineText(doc, text, normal, mono);
        inner.add(body, BorderLayout.CENTER);
        return new BubbleRow(inner, align == FlowLayout.RIGHT);
    }

    private JPanel makeCodeBlock(String code, String lang) {
        JPanel panel = new JPanel(new BorderLayout(0, 0));
        panel.setBackground(COL_CODE_BG);
        panel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(60, 60, 60), 1, true),
            JBUI.Borders.empty(2)));
        panel.setAlignmentX(Component.LEFT_ALIGNMENT);

        // Header
        JPanel hdr = new JPanel(new BorderLayout());
        hdr.setBackground(new Color(50, 50, 50));
        hdr.setBorder(JBUI.Borders.empty(2, 8));
        JLabel langLabel = new JLabel(lang.isEmpty() ? "code" : lang);
        langLabel.setForeground(new Color(180, 180, 180));
        langLabel.setFont(langLabel.getFont().deriveFont(Font.BOLD, 10f));
        JButton copyBtn = new JButton("Copy");
        copyBtn.setFont(copyBtn.getFont().deriveFont(9f));
        copyBtn.setFocusPainted(false);
        copyBtn.addActionListener(e ->
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new java.awt.datatransfer.StringSelection(code), null));
        hdr.add(langLabel, BorderLayout.WEST);
        hdr.add(copyBtn,   BorderLayout.EAST);

        JTextArea codeArea = new JTextArea(code);
        codeArea.setEditable(false);
        codeArea.setBackground(COL_CODE_BG);
        codeArea.setForeground(COL_CODE_FG);
        codeArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        codeArea.setMargin(JBUI.insets(8));
        codeArea.setTabSize(4);

        int lines = Math.min(code.split("\n").length, 15);
        codeArea.setRows(lines);

        panel.add(hdr, BorderLayout.NORTH);
        panel.add(new JScrollPane(codeArea), BorderLayout.CENTER);
        panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, panel.getPreferredSize().height + 60));
        return panel;
    }

    private void renderInlineText(StyledDocument doc, String text, Style normal, Style mono) {
        // Split on `inline code` markers
        String[] parts = text.split("`", -1);
        try {
            for (int i = 0; i < parts.length; i++) {
                doc.insertString(doc.getLength(), parts[i], i % 2 == 0 ? normal : mono);
            }
        } catch (BadLocationException ignored) {}
    }

    private void addMessage(Component c) {
        // A bubble owns its own width and alignment; anything else (code blocks, proposals)
        // spans the full width and is pinned to its preferred height so BoxLayout cannot
        // stretch it into the leftover vertical space.
        if (c instanceof JPanel p && !(c instanceof BubbleRow)) {
            p.setAlignmentX(Component.LEFT_ALIGNMENT);
            p.setMaximumSize(new Dimension(Integer.MAX_VALUE, p.getPreferredSize().height));
        }
        messagesPanel.add(c);
        messagesPanel.add(Box.createVerticalStrut(6));
        messagesPanel.revalidate();
        // Scroll to bottom
        SwingUtilities.invokeLater(() -> {
            JScrollBar sb = scrollPane.getVerticalScrollBar();
            sb.setValue(sb.getMaximum());
        });
    }

    private void clearAll() {
        cancelled.set(true);
        conversation.incrementAndGet();
        history.clear();
        steering.clear();
        queued.clear();
        renderQueue();
        messagesPanel.removeAll();
        messagesPanel.revalidate();
        messagesPanel.repaint();
        appendSystemMessage("Chat cleared. Ready.");
    }

    /**
     * The message list. Tracking the viewport width is what makes bubbles wrap at all:
     * without it the box is as wide as its widest child asks to be, and the scroll pane
     * offers a horizontal scrollbar instead of re-flowing the text.
     */
    private static final class MessagesPanel extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public boolean getScrollableTracksViewportWidth()     { return true; }
        @Override public boolean getScrollableTracksViewportHeight()    { return false; }

        @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return 16;
        }
        @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return orientation == SwingConstants.VERTICAL ? visible.height : visible.width;
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<LLMClient.ChatMessage> buildMessages(String userMessage) {
        List<LLMClient.ChatMessage> msgs = new ArrayList<>();
        msgs.add(new LLMClient.ChatMessage("system",
            "You are an expert AI programming assistant embedded in IntelliJ IDEA. " +
            "Help with code, debugging, architecture, and best practices. " +
            "When proposing code changes, always wrap the code in ```language\\n...``` fences " +
            "so the IDE can offer to apply them directly. " +
            "Be concise and precise. Reference the user's actual code when relevant."));
        msgs.addAll(history);
        msgs.add(new LLMClient.ChatMessage("user", userMessage));
        return msgs;
    }

    private String getGitDiff() {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "diff", "--cached");
            pb.directory(new java.io.File(Objects.requireNonNull(project.getBasePath())));
            Process proc = pb.start();
            String out = new String(proc.getInputStream().readAllBytes());
            if (out.isBlank()) {
                pb = new ProcessBuilder("git", "diff");
                pb.directory(new java.io.File(project.getBasePath()));
                proc = pb.start();
                out = new String(proc.getInputStream().readAllBytes());
            }
            return out.isBlank() ? "No git diff available." : out;
        } catch (Exception e) {
            return "Could not retrieve git diff: " + e.getMessage();
        }
    }

    private static int countLines(String s) {
        if (s == null || s.isEmpty()) return 0;
        return s.split("\n").length;
    }

    private static String projectKey(Project p) {
        String key = p.getBasePath();
        return key != null ? key : p.getName();
    }
}
