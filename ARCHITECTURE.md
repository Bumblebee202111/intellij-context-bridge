# System Architecture

The plugin consists of five decoupled layers. Implementation details for each layer are left to the developer, provided the underlying inputs and outputs remain consistent.

## 1. UI Layer (Tool Window)
* **Native Interface:** Built using standard IntelliJ platform components (`EditorTextField` for prompts, `ActionToolbar` for actions, `AsyncProcessIcon` for background tasks) to ensure a seamless, first-class IDE experience.
* **Switchable Canvas & Persistent Composer:** Combines a switchable main viewport (`Context` tree vs. chronological `Chat` timeline with inline tool cards) above a persistent bottom prompt composer.
* **Unified Context Tree:** Renders a single Project-style tree integrating `Staged Context` (populated by AI read requests, drag-and-drop, clipboard file/path paste, and external MCP tools), dynamic `Suggested Context`, the primary project root (with lazy-loaded excluded/ignored directories), and optional `External Context` roots (automatically mounting enclosing project roots when attaching external files). Resolves VFS metadata off the EDT, updates subtrees partially, and preserves section-scoped expansion, selection, and scroll state.
* **Dual-Prefix Composer (`/` & `@`) & Selection Capture:** Supports inline auto-completion for `/` slash commands and `@` mentions (promoting whole-file mentions to `Complete`, or finishing with `#` for slice-only `@path#L..` line ranges), plus an editor/console action to insert selected line references or inline fenced snippets for non-local buffers.
* **Intent Selection:** Segmented controls allow users to quickly specify the desired AI behavior (e.g., Ask vs. Edit) to tailor the underlying system instructions and constraints.

## 2. Context Extraction & Suggestion Engine
* **PSI Parser (Program Structure Interface):** Walks the syntax tree to extract structural APIs (public signatures, properties, class structures) for `Skeleton` mode while stripping internal logic and unused imports. Uses dynamic Extension Points (`skeletonExtractor` and `graphExtractor`) with optional plugin dependencies to support Kotlin, Java, JS, TS, and Vue across different JetBrains IDEs. Non-code files safely indicate presence while omitting raw contents.
* **Context Suggestion Engine:**
  * *Heuristic Seeds:* Monitors active editors, background tabs, Git modifications, and `Complete` context files (including `@`-mentioned files) to identify the user's current working set.
  * *Graph Traversal & Caching:* Searches outgoing dependencies and incoming usages from seed files in the background, caching per-seed graph results to avoid redundant PSI traversals.
  * *Mathematical Scoring:* Utilizes Inverse Document Frequency (IDF) scoring to penalize ubiquitous utility classes from polluting suggestions.
  * *Smart Omission:* Suppresses suggestions if a file has already reached its maximum context capability or its maximum state is already in the deduplication cache.
  * *Concurrency:* Executes asynchronously within IDE-managed Coroutines and yielding `readAction` blocks so the UI and editor never stutter.
* **Capability Checker:** Evaluates file extensions and MIME types to prevent encoding errors from opaque binaries, while identifying supported media files to encode as Base64 attachments.

## 3. State & Memory Manager
* **Session Tracker:** Maintains the lifecycle of the conversation using persistent timelines of outgoing user turns and incoming model turns, enabling turn editing, undo, and deep auditing.
* **Project Configurator:** Parses local configuration files (e.g., `.aicontext`) on load to automatically route specific files and directories to their preferred context states. Defaults to restoring the exact context from the last session turn if one exists.
* **State Engine:** Tracks context states dynamically via a fast, thread-safe in-memory cache, aggregating directory states bottom-up based on their children. Strictly ties event listeners to UI-bound disposables to prevent memory leaks.
* **Universal Deduplication Engine:**
  * Hashes the extracted text or metadata of a file per context level, utilizing data-source-specific modification stamps (VFS, in-memory `Document`, and committed PSI) for fast, unsaved-edit-aware cache retrieval.
  * If a file is requested again at the exact same context state and its hash is unchanged, it is omitted from the payload to prevent context bloat.
  * The deduplication cache is dynamically folded from the session history, ensuring synchronization even if past turns are deleted.

## 4. Transport & Application Layer
* **Payload Generator:** Compiles extracted context, unified system instructions, and user prompts into a structured JSON object. Files use dynamically sized Markdown fences to prevent backtick collisions, while omitted non-code skeletons, binaries, and empty directories collapse into a compact workspace manifest; `<project_context>` is omitted entirely when all files are deduplicated. Slice-only `@path#L..` references materialize live line ranges into `<focused_selections>` without altering file context, command bodies remain unindented inside `<applied_commands>`, and user intent is anchored at the end via `<user_prompt mode="...">`.
* **Bridge Mechanism:**
  * *Server:* A local Ktor server embedded in the IDE that starts on project open with dynamic port binding across concurrent IDE instances. Hosts both the origin-validated WebSocket bridge (enforcing exclusive 1:1 project-to-tab ownership, canonical pathname saved-chat rebinding with unsaved new-chat promotion, and a two-way diagnostic pipeline) and a stateless local MCP Streamable HTTP endpoint (`/mcp`) for external scouting tools to stage files directly into IDE context.
  * *Client:* A browser userscript that maintains connections to active IDEs. Automates the AI Studio web UI (system instruction cards, model selectors, drag-and-drop attachments), intercepts shortcuts, and manages transient state machines via state snapshots. Politely coexists with normal AI Studio usage by implicitly detecting Bridge Chats via active System Instructions, maintains per-model persistent parameter memory, and automatically syncs completed Bridge Chat responses (including web-initiated and regenerated turns) using unfocused-safe clipboard interception and hidden-tab visibility recovery.
* **Tool Call & Action Orchestrator:** Relies on automated native UI actions (e.g., "Copy as Markdown") to extract sanitized AI responses. Parses tool calls via a CDATA-aware XML scanner into a unified `AgentTool` hierarchy (read requests, file mutations, and commit message filling) and renders them as inline interactive cards in the Chat timeline. Edit turns open in a lazy diff chain with turn-level `Review All`, live applied-status tracking, in-diff new-file creation, `Accept & Next`, and a passive per-turn `LocalHistory` label; anchored partial edits reconstruct complete full-file diffs in memory when all anchors resolve unambiguously (enabling `Accept All` alongside `Apply Visible`), falling back to raw partial diffs (`Apply Visible` only) otherwise.

## 5. Command Engine
* **Slash Commands:** A user-invoked macro system for workflow state transitions (e.g., `/aicontext`, `/plan`, `/commit`, `/review-bugs`, `/cmd`). Commands can be stacked via UI tokens and are dynamically interpolated into `<applied_commands>` XML blocks before the user's manual request.
* **Dynamic Context Interpolation:** Supports template variables (e.g., `{{vcs_diff}}`) inside command definitions, enabling macros to pull active IDE runtime state on demand.
* **Shadow Registry:** Commands are defined via Markdown files with YAML frontmatter. A background service loads built-in defaults and allows project-specific overrides via a local `.contextbridge/commands/` directory.