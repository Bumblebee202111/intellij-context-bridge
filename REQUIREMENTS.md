# Core Requirements & Constraints

## 1. Context States & File Types
The system MUST support two primary context states for files:
* **Complete (Default):** The complete raw text or encoded media of the file.
* **Skeleton:**
  * *For code files:* Extracts the structural API. It MUST include class/interface declarations, signatures (including intra-module modifiers like `internal` or `package-private`), compile-time constants, documentation, and required imports. It MUST explicitly strip method bodies and private internal logic.
  * *For non-code files:* Indicates the file's presence in the context while omitting its raw contents.
* **Capability Constraints:** The system MUST cap specific file types (e.g., opaque binaries, empty directories) at the Skeleton state to prevent false context expectations.
* **Focused Selections:** Slice-only `@path#L..` mentions (via `#` completion or editor selection capture) MUST materialize only the referenced live lines into `<focused_selections>` without promoting the parent file to `Complete`, falling back to inline fenced snippets for non-local buffers or whitespace paths.
* **Diagnostics:** The system MUST support an optional mechanism to append active IDE diagnostics (compiler errors/warnings) for selected files.

## 2. Context Deduplication & Session History
The system MUST track the state of the conversation to prevent context bloat and maintain synchronization with the LLM.
* *Turn Tracking:* State is maintained as a persistent timeline of user turns, allowing users to undo, edit, or delete specific payloads while preserving their working context selection.
* *Deduplication:* The system MUST hash the live extracted contents of requested files (reflecting unsaved editor documents and committed PSI skeletons). If a file is requested at the same context state in a subsequent turn and its extracted hash is unchanged, the system MUST omit it entirely from the new payload.
* *Ephemeral Tasks:* Specialized workflows (e.g., background commit generation) MUST execute invisibly, utilizing pre-execution snapshots to restore the user's prior model and parameter state, and bypass session history to prevent context bloat. If a required model switch fails, the workflow MUST abort auto-submission and leave the prompt unsent to protect flagship model quotas.
* *Constraint:* The system MUST NOT generate chatty placeholders (e.g., `[File unchanged]`) in the payload for deduplicated files.

## 3. System Instructions & Intent Modes
The system MUST separate static behavioral directives from the dynamic project context.
* *Intent Modes:* The system MUST support distinct interaction modes ("Ask" for read-only analysis and "Edit" for code generation), enforced via unified system instructions and XML micro-anchoring (`<user_prompt mode="...">`).
* *Implicit UI Detection:* The companion userscript MUST politely coexist with normal web UI usage by implicitly detecting the Context Bridge system instructions, disabling its custom UI and shortcut interception in standard chats.
* *Edit & Tool Formatting Constraints:* In generation modes, all file modifications MUST use namespaced XML tags (e.g., `<ide:propose_edit>`) wrapped inside Markdown code blocks (using longer fences when payloads contain triple backticks) to prevent native function-call UI interception. Code payloads MUST be wrapped in `<![CDATA[...]]>` sections to prevent XML escaping and auto-indentation drift, and tool parsing MUST be CDATA-aware and preserve leading indentation.
* *Diff Anchoring:* For partial edits to code or text files, the AI MUST collapse unchanged regions into single unindented column-0 dividers (`⋮`, with legacy comment placeholder compatibility) and separate every divider from an edit with distinctive, unchanged verbatim lines—stepping past lone braces or delimiters so both sides lock unambiguously.
* *Extraction Constraints:* The system MUST rely on automated native UI actions (e.g., simulated clipboard copy) rather than raw DOM scraping so internal LLM thoughts and HTML artifacts are stripped. Clipboard interception MUST work without requiring tab focus or clobbering the OS clipboard, auto-sync completed Bridge Chat turns (including web-initiated and regenerated turns) with visibility recovery when hidden, and keep a diagnostic bridge to verify DOM automation stability under browser throttling.
* *Context Awareness & Tool Gatekeeping:* The AI MUST be provided with XML-based tool schemas (e.g., `<ide:read_file>`, `<ide:delete_file>`). All tool calls MUST be intercepted for manual user approval or visual review, and the prompt MUST forbid redundantly reading files already provided in full.

## 4. Proactive Context Suggestions
The system MUST provide an intelligent, reactive suggestion engine to act as a staging area and reduce user cognitive load when selecting context.
* *Heuristics & Mentions:* The engine MUST evaluate files based on Git modifications, active/open editor tabs, whole-file `@` mentions (auto-promoted to `Complete`), and 1st-degree incoming/outgoing PSI relationships.
* *Smart Omission:* The engine MUST explicitly exclude files that have already reached their maximum context capability or whose maximum state is already stored in the deduplication cache.
* *Relevance Filtering:* Unbounded usage searches MUST be mathematically penalized (e.g., Inverse Document Frequency) to prevent ubiquitous utility classes from flooding the suggestions.
* *Performance & Compatibility Constraints:* Graph analysis MUST run asynchronously off the EDT so editor typing and UI responsiveness are never blocked, and language-specific PSI extractors MUST remain optional to preserve cross-IDE compatibility.

## 5. Project Configuration (`.contextbridge`)
The plugin MUST support reading local configuration directories (e.g., `.contextbridge/`) at the project root.
* *Context Routing:* Defines default context routing (`.aicontext`) by auto-selecting directories and files upon a fresh session initialization.
* *Command Shadowing:* Defines project-specific Slash Commands (`commands/*.md`) via Markdown with YAML frontmatter, allowing local macros to seamlessly shadow/override built-in plugin defaults.
* *Command Composition:* The system MUST support stacking multiple commands (e.g., `/research /plan`). It MUST NOT expand command bodies into the UI text area. Instead, it MUST dynamically combine them in the payload using explicit XML semantic boundaries (`<applied_commands>`) to prevent directive collisions.
* *Dynamic Context Variables:* Commands MUST support runtime variable interpolation (e.g., `{{vcs_diff}}`) to pull live IDE environment state dynamically without bloating static chat prompts.
* *Command Design Constraints:* Command definitions MUST use brief, dense, positive instructions that trust frontier models' capabilities rather than conversational padding or micromanaging checklists. Review prompts MUST employ targeted lenses (e.g., bugs, simplification, architecture, product) prioritized by ROI and practical risk/impact.

## 6. Diff-Based Application
The plugin MUST NOT silently create or overwrite local files. All incoming code from the AI MUST be routed through a visual side-by-side diff interface before touching disk (including new files, created only upon explicit in-diff `Create & Apply`), unless explicitly requested via a native IDE integration (e.g., Commit Message auto-fill). Multi-file edit turns SHOULD open in a lazy diff chain with sequential navigation (`Review All`, `Accept & Next`), event-driven applied-status tracking, and a passive per-turn `LocalHistory` label prior to mutation. When anchored partial patches resolve unambiguously against the local file, the plugin SHOULD reconstruct a complete full-file diff in memory and expose `Accept All` alongside `Apply Visible`; if any anchor is missing or ambiguous, it MUST fall back to a raw partial diff with `Apply Visible` only (skipping omission dividers). Destructive actions (like file deletion or renaming) MUST be routed through native IDE refactoring dialogs to ensure structural safety.

## 7. Non-Goals (Out of Scope)
* Direct integration with OpenAI/Anthropic/Google REST APIs.
* Autonomous agentic loops (the AI cannot execute terminal commands or trigger file reads without explicit, manual user intervention and approval).
* Autonomous model-invoked Skills (all workflow directives MUST be explicitly user-invoked via Commands to keep simple, preserve AI Studio RPD quotas and user direction).