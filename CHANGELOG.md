<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# intellij-context-bridge Changelog

*Note: As this is an experimental project primarily for personal use, this changelog is maintained informally. It tracks high-level capabilities rather than strict semantic versioning or granular commits.*

## [Unreleased]
### Core Capabilities Implemented
- **Batch Diff Review & Anchor-Based Reconstruction**: Lazy multi-file `DiffRequestChain` (`Review All`, `Accept & Next`, in-diff `Create & Apply`, live applied-status badges, and passive `LocalHistory` labels), column-0 `⋮` full-file reconstruction with raw-partial fallback, and dynamic `Accept All` / `Apply Visible` actions.
- **Resilient Request/Response Formatting**: Dynamic Markdown fences preventing backtick collisions, compact manifests for omitted non-code/binary files, flush command bodies, and a CDATA-aware XML tool scanner preserving indentation and CDATA splits.
- **Unfocused & Unified Response Auto-Sync**: Focus-independent clipboard interception without clobbering the OS clipboard, automatic response syncing for IDE-sent, web-typed, and regenerated turns, hidden-tab visibility retry, and unsaved new-chat binding promotion.
- **Staged Context & Local MCP Endpoint (`/mcp`)**: Unified `Staged Context` tree section fed by AI read requests, file/path paste, drag-and-drop, and a stateless local MCP Streamable HTTP tool (`stage_context_files`) for external scouting agents.
- **External Context & Lazy Excluded Directories**: Attach and persist external files/folders with automatic enclosing project-root detection, lazy expansion of excluded/ignored directories, `@` mentions, and `read_file` support.
- **Explicit `@` Mentions & Slice-Only `#L` Selections**: Inline `@` file/folder completion (promoting whole files to `Complete`), `#` slice completion, and editor/console selection capture (`Alt+Shift+B`) emitting slice-only `<focused_selections>` without promoting parent files (falling back to inline fenced snippets for non-local buffers).
- **Granular Read Actions & Unsaved-Edit-Aware Caching**: Off-EDT tree rendering, yielding/document-committed read actions, and per-level content/PSI-graph caching keyed by VFS, Document, and committed PSI stamps.
- **Cross-IDE & Multi-Language Support**: Optional plugin dependencies and AST Skeleton/Graph extractors for Kotlin, Java, JavaScript, TypeScript, and Vue.
- **Polite Userscript & Per-Model Memory**: Implicit Bridge chat detection via System Instructions, persistent per-model parameter memory, and exact state snapshot restoration.
- **Diagnostic Bridge**: Two-way IDE-to-userscript telemetry to verify background DOM automation health under browser throttling.
- **Slash Commands & Meta-Commands**: Stackable `/aicontext`, `/plan`, `/lore`, `/commit`, `/cmd`, and targeted `/review-*` macros with `.contextbridge/commands/` shadowing and `{{vcs_diff}}` interpolation.
- **Unified Context & Chat Workspace**: Switchable Project-style context tree and chronological chat timeline with persistent prompt composer and inline tool cards (`read_file`, `propose_edit`, `rename_file`, `delete_file`, and `fill_commit_message`).
- **Ephemeral Commit Workflow**: One-click AI commit message generation from VCS panels with transient model configuration, chat cleanup, and downward Swing input injection.
- **Proactive Context Suggestions**: Background suggestion staging tree driven by active tabs, Git changes, `@` mentions, and IDF-weighted PSI usage searches with smart cache omission.
- **Session History & Deduplication**: Persistent turn timeline with turn edit/undo support and hash-based payload deduplication.
- **Multi-Project WebSocket Mesh**: Dynamic local port binding, origin-validated WebSockets, exclusive 1:1 project-to-tab ownership, canonical pathname saved-chat rebinding, and automated native "Copy as Markdown" response extraction.