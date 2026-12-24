# Development Roadmap

*Note: This project evolves organically through active dogfooding. This document serves as an idea backlog rather than a strict sequential plan.*

## Completed Milestones
- Core Context Tree UI, `.aicontext` Routing, Lazy Excluded Directories, & Session Deduplication
- Multi-Language AST Skeleton & Graph Extractors (Kotlin, Java, JS, TS, Vue) with Cross-IDE Support
- Proactive Context Suggestion Engine (Editor/Git/Mention Seeds, IDF Scoring, Per-Seed Caching)
- `Staged Context`, External Context Mounting, & Local Antigravity MCP Integration (`/mcp`)
- Inline `@` Mentions, Slice-Only `@path#L..` Selection Capture, & Stackable `/` Slash Commands with Dynamic Variables
- Unified Intent Architecture (`ASK` vs `EDIT`), Dynamic Fencing, & CDATA-Aware `ide:` Tool Protocol
- Batch Lazy Diff Chain (`Review All`, In-Diff New-File Creation, Live Status, `LocalHistory` Labels), Anchor-Based Full-File Reconstruction (`⋮`), & Native Refactoring
- Multi-Project WebSocket Bridge, Polite AI Studio Coexistence, Unfocused/Web-Turn Auto-Sync, Per-Model Memory, & Diagnostic Bridge
- Ephemeral AI Commit Generation Workflow with Snapshot Restoration

## Upcoming Focus

**Engineering Context (Git & Diagnostics)**
* [ ] On-demand insertion of selected active-editor compiler errors/warnings into the prompt.
* [ ] Action to auto-select uncommitted/modified files from `git status`.
* [ ] Option to send Git diffs for modified files already cached in session history.

**Prompt & Extraction Resilience**
* [ ] Monitor AI Studio frontend updates to keep XML tool tags and DOM automation resilient.

## Future Explorations
**Read-Only Tool Calling**
* [ ] IDE-side execution and result transmission for safe read-only queries (e.g., search, find usages).