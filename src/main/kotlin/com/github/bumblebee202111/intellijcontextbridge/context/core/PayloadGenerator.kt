package com.github.bumblebee202111.intellijcontextbridge.context.core

import com.github.bumblebee202111.intellijcontextbridge.commands.CommandContextAction
import com.github.bumblebee202111.intellijcontextbridge.commands.CommandRegistryService
import com.github.bumblebee202111.intellijcontextbridge.state.ContextLevel
import com.github.bumblebee202111.intellijcontextbridge.state.ContextState
import com.github.bumblebee202111.intellijcontextbridge.state.FileStateRecord
import com.github.bumblebee202111.intellijcontextbridge.state.IntentMode
import com.github.bumblebee202111.intellijcontextbridge.state.UserTurn
import com.github.bumblebee202111.intellijcontextbridge.utils.ContextCapabilityUtil
import com.github.bumblebee202111.intellijcontextbridge.vcs.VcsUtil
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import kotlinx.coroutines.CancellationException
import java.util.Base64

object PayloadGenerator {

    private val FILE_MENTION_REGEX = Regex(
        """(?:^|\s)@((?:[a-zA-Z]:[/\\])?[a-zA-Z0-9_./\$-]+)(?:#L(\d+)(?:-L?(\d+))?)?"""
    )
    private val VCS_DIFF_TOKEN_REGEX = Regex("(?<!`)\\{\\{vcs_diff\\}\\}(?!`)")

    private object NeedsPsiCommit

    private data class FocusedSelection(
        val file: VirtualFile,
        val startLine: Int,
        val endLine: Int
    )

    private fun loadPrompt(filename: String): String {
        return PayloadGenerator::class.java.getResourceAsStream("/prompts/$filename")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: throw IllegalStateException("Missing required prompt resource: $filename")
    }

    private fun needsPsiCommit(project: Project, file: VirtualFile, level: ContextLevel): Boolean {
        if (level != ContextLevel.SKELETON || file.isDirectory || !ContextCapabilityUtil.isTextFile(file)) {
            return false
        }
        val cachedDoc = FileDocumentManager.getInstance().getCachedDocument(file) ?: return false
        return PsiDocumentManager.getInstance(project).isUncommited(cachedDoc)
    }

    private suspend fun <T> readForFile(
        project: Project,
        file: VirtualFile,
        level: ContextLevel,
        shouldCheckCommit: () -> Boolean = { true },
        block: () -> T
    ): T {
        val fastResult = readAction {
            ProgressManager.checkCanceled()
            if (file.isValid && shouldCheckCommit() && needsPsiCommit(project, file, level)) {
                NeedsPsiCommit
            } else {
                block()
            }
        }
        if (fastResult !== NeedsPsiCommit) {
            @Suppress("UNCHECKED_CAST")
            return fastResult as T
        }
        return constrainedReadAction(ReadConstraint.withDocumentsCommitted(project)) {
            ProgressManager.checkCanceled()
            block()
        }
    }

    fun getFileHash(project: Project, contextState: ContextState, file: VirtualFile, level: ContextLevel): String {
        ProgressManager.checkCanceled()
        if (file.isDirectory) return "EMPTY_DIR"
        val stamp = contextState.getContentStamp(file, level)
        contextState.getCachedHash(file, level, stamp)?.let { return it }

        return if (ContextCapabilityUtil.isTextFile(file)) {
            val extractedText = extractTextContent(project, file, level) ?: "OMITTED_NON_CODE_SKELETON"
            contextState.cacheContentHash(file, level, extractedText, stamp)
        } else if (level == ContextLevel.COMPLETE) {
            contextState.cacheContentHash(file, level, "${file.modificationStamp}_${file.length}", stamp)
        } else {
            contextState.cacheHash(file, level, "OMITTED_BINARY_SKELETON", stamp)
        }
    }

    fun isFileDeduped(
        project: Project,
        contextState: ContextState,
        file: VirtualFile,
        level: ContextLevel,
        dedupCache: Map<String, FileStateRecord>
    ): Boolean {
        val relativePath = contextState.getRelativePath(file)
        val cachedRecord = dedupCache[relativePath] ?: return false
        if (cachedRecord.level != level) return false

        return try {
            getFileHash(project, contextState, file, level) == cachedRecord.hash
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    suspend fun findDedupedFiles(
        project: Project,
        contextState: ContextState
    ): Set<VirtualFile> {
        val cache = contextState.getDedupCache()
        if (cache.isEmpty()) return emptySet()

        val dedupedFiles = mutableSetOf<VirtualFile>()
        for ((file, currentLevel) in contextState.fileStates) {
            if (currentLevel == ContextLevel.NONE || currentLevel == ContextLevel.MIXED) continue

            val isDeduped = readForFile(
                project = project,
                file = file,
                level = currentLevel,
                shouldCheckCommit = { cache[contextState.getRelativePath(file)]?.level == currentLevel }
            ) {
                file.isValid && isFileDeduped(project, contextState, file, currentLevel, cache)
            }

            if (isDeduped) {
                dedupedFiles.add(file)
            }
        }
        return dedupedFiles
    }

    private fun extractRawText(file: VirtualFile): String {
        return FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: VfsUtilCore.loadText(file)
    }

    private fun extractTextContent(project: Project, file: VirtualFile, level: ContextLevel): String? {
        return if (level == ContextLevel.COMPLETE) {
            extractRawText(file)
        } else {
            PsiSkeletonExtractor.extract(project, file)
        }
    }

    suspend fun generatePayload(
        project: Project,
        contextState: ContextState,
        userPrompt: String,
        intentMode: IntentMode,
        isCommit: Boolean = false,
        dynamicVariables: Map<String, String> = emptyMap(),
        alreadyAppliedCommands: Set<String> = emptySet()
    ): PayloadGenerationResult {
        val attachments = mutableListOf<AiAttachment>()

        val currentCache = contextState.getDedupCache()
        val newTurn = UserTurn(prompt = userPrompt, mode = intentMode)

        // 1. System Instructions
        val systemInstructionsText = loadPrompt("system_base.md")

        val commandRegistry = project.service<CommandRegistryService>()
        val (rawCommands, remainingPrompt) = commandRegistry.parseLeadingCommands(userPrompt)
        val appliedCommands = rawCommands.map { cmd ->
            if (VCS_DIFF_TOKEN_REGEX.containsMatchIn(cmd.promptBody)) {
                val diff = dynamicVariables["vcs_diff"] ?: readAction { VcsUtil.getProjectDiff(project) }
                cmd.copy(promptBody = VCS_DIFF_TOKEN_REGEX.replace(cmd.promptBody) { diff })
            } else {
                cmd
            }
        }
        val (effectiveFileStates, focusedSelections) = readAction {
            val targetMap: MutableMap<VirtualFile, ContextLevel> = if (isCommit) {
                mutableMapOf<VirtualFile, ContextLevel>().apply {
                    if (rawCommands.none { it.contextAction == CommandContextAction.REPLACE }) {
                        contextState.ensureInitialized()
                        putAll(contextState.fileStates)
                    }
                }
            } else {
                contextState.ensureInitialized()
                contextState.fileStates
            }

            for (cmd in rawCommands) {
                if (isCommit || cmd.name !in alreadyAppliedCommands) {
                    contextState.applyCommandContext(cmd, targetMap)
                }
            }

            val selections = LinkedHashSet<FocusedSelection>()
            if (remainingPrompt.contains('@')) {
                for (match in FILE_MENTION_REGEX.findAll(remainingPrompt)) {
                    ProgressManager.checkCanceled()
                    val startStr = match.groupValues[2]
                    val endStr = match.groupValues[3]
                    val rawPath = if (startStr.isEmpty()) {
                        match.groupValues[1].trimEnd('.', ',', ':', ';', ')', ']')
                    } else {
                        match.groupValues[1]
                    }
                    if (rawPath.isNotEmpty()) {
                        val mentionedFile = contextState.resolveFile(rawPath)
                        if (mentionedFile != null && mentionedFile.exists()) {
                            val startLine = startStr.toIntOrNull()
                            if (startLine != null) {
                                val endLine = endStr.toIntOrNull() ?: startLine
                                selections.add(FocusedSelection(mentionedFile, startLine, endLine))
                            } else {
                                contextState.applyFileMention(mentionedFile, targetMap)
                            }
                        }
                    }
                }
            }

            val snapshot: Map<VirtualFile, ContextLevel> = if (isCommit) targetMap else HashMap(targetMap)
            snapshot to selections.toList()
        }

        val sortedFiles = effectiveFileStates.entries
            .filter { it.value != ContextLevel.NONE }
            .sortedBy { it.key.path }

        val fileSections = mutableListOf<String>()
        val manifestEntries = mutableListOf<String>()
        val sentFullFiles = mutableSetOf<VirtualFile>()

        for ((file, level) in sortedFiles) {
            val processed = readForFile(project, file, level) {
                processFileEntry(project, contextState, file, level, currentCache)
            } ?: continue

            processed.record?.let { newTurn.sentFiles[processed.relativePath] = it }

            when (val entry = processed.rendered) {
                is RenderedFileEntry.Section -> {
                    entry.attachment?.let { attachments.add(it) }
                    if (level == ContextLevel.COMPLETE && entry.attachment == null) {
                        sentFullFiles.add(file)
                    }
                    fileSections.add(entry.markdown)
                }
                is RenderedFileEntry.Manifest -> manifestEntries.add(entry.line)
                null -> Unit
            }
        }

        val focusedSelectionSections = mutableListOf<String>()
        for (selection in focusedSelections) {
            val rendered = readAction {
                ProgressManager.checkCanceled()
                val file = selection.file
                if (!file.isValid || file.isDirectory || !ContextCapabilityUtil.isTextFile(file)) {
                    return@readAction null
                }

                val rawText = try {
                    extractRawText(file)
                } catch (_: Exception) {
                    return@readAction null
                }
                val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n")
                val lines = normalized.split('\n')
                val effectiveLineCount = if (lines.size > 1 && lines.last().isEmpty()) lines.size - 1 else lines.size
                if (effectiveLineCount == 0) return@readAction null

                val rawStart = minOf(selection.startLine, selection.endLine)
                val rawEnd = maxOf(selection.startLine, selection.endLine)
                val startLine = rawStart.coerceIn(1, effectiveLineCount)
                val endLine = rawEnd.coerceIn(startLine, effectiveLineCount)

                if (file in sentFullFiles && startLine == 1 && endLine == effectiveLineCount) {
                    return@readAction null
                }

                val slice = lines.subList(startLine - 1, endLine).joinToString("\n")
                val relativePath = contextState.getRelativePath(file)
                val extension = file.extension?.lowercase() ?: ""
                val rangeLabel = if (startLine == endLine) "L$startLine" else "L$startLine-$endLine"
                val fence = fenceFor(slice)
                "### `$relativePath` ($rangeLabel)\n$fence${getMarkdownLang(extension)}\n$slice\n$fence\n"
            }
            if (rendered != null) {
                focusedSelectionSections.add(rendered)
            }
        }

        val markdownText = buildString {
            // 2. Project Context
            if (fileSections.isNotEmpty() || manifestEntries.isNotEmpty()) {
                appendLine("<project_context>")
                appendLine()

                for (section in fileSections) {
                    appendLine(section)
                }

                if (manifestEntries.isNotEmpty()) {
                    appendLine("### Workspace Manifest (Omitted Contents)")
                    for (entry in manifestEntries) {
                        appendLine(entry)
                    }
                    appendLine()
                }

                appendLine("</project_context>")
                appendLine()
            }

            if (focusedSelectionSections.isNotEmpty()) {
                appendLine("<focused_selections>")
                appendLine()
                for (section in focusedSelectionSections) {
                    appendLine(section)
                }
                appendLine("</focused_selections>")
                appendLine()
            }

            if (appliedCommands.isNotEmpty()) {
                appendLine("<applied_commands>")
                for (cmd in appliedCommands) {
                    appendLine("<command name=\"${cmd.name}\">")
                    appendLine(cmd.promptBody.trim())
                    appendLine("</command>")
                }
                appendLine("</applied_commands>")
                appendLine()
            }

            // 3. User Prompt
            val modeString = if (intentMode == IntentMode.ASK) "ASK" else "EDIT"
            appendLine("<user_prompt mode=\"$modeString\">")
            if (remainingPrompt.isNotBlank()) {
                appendLine(remainingPrompt)
            }
            appendLine("</user_prompt>")
        }

        val payload = AiPayload(
            systemInstructions = systemInstructionsText,
            text = markdownText,
            attachments = attachments,
            isCommit = isCommit
        )
        return PayloadGenerationResult(
            payload = payload,
            turn = newTurn
        )
    }

    private fun processFileEntry(
        project: Project,
        contextState: ContextState,
        file: VirtualFile,
        level: ContextLevel,
        currentCache: Map<String, FileStateRecord>
    ): ProcessedFileEntry? {
        ProgressManager.checkCanceled()
        if (!file.isValid) return null
        if (file.isDirectory && file.children.isNotEmpty()) return null

        val relativePath = contextState.getRelativePath(file)
        val previousRecord = currentCache[relativePath]
        val extension = file.extension?.lowercase() ?: ""
        val isText = !file.isDirectory && ContextCapabilityUtil.isTextFile(file)

        return try {
            if (file.isDirectory) {
                val currentHash = "EMPTY_DIR"
                val isDeduped = previousRecord?.level == level && previousRecord.hash == currentHash
                val record = FileStateRecord(level, currentHash, wasDeduped = isDeduped)
                return ProcessedFileEntry(
                    relativePath = relativePath,
                    record = record,
                    rendered = if (isDeduped) null else RenderedFileEntry.Manifest("- `$relativePath/` (Empty Directory)")
                )
            }

            if (!isText) {
                val currentHash = getFileHash(project, contextState, file, level)
                val isDeduped = previousRecord?.level == level && previousRecord.hash == currentHash
                val record = FileStateRecord(level, currentHash, wasDeduped = isDeduped)
                if (isDeduped) {
                    return ProcessedFileEntry(relativePath, record, rendered = null)
                }

                val mime = ContextCapabilityUtil.getMediaMimeType(extension)
                return if (level == ContextLevel.COMPLETE && mime != null) {
                    try {
                        val bytes = file.contentsToByteArray()
                        val base64 = Base64.getEncoder().encodeToString(bytes)
                        ProcessedFileEntry(
                            relativePath = relativePath,
                            record = record,
                            rendered = RenderedFileEntry.Section(
                                markdown = "### 🖼️ `$relativePath` (Attached Media)\n*(This file has been attached to the prompt natively)*\n",
                                attachment = AiAttachment(file.name, mime, base64)
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ProcessedFileEntry(
                            relativePath = relativePath,
                            record = null,
                            rendered = RenderedFileEntry.Section("### ❌ `$relativePath` (Error reading file: ${e.message})\n")
                        )
                    }
                } else if (mime != null) {
                    ProcessedFileEntry(relativePath, record, RenderedFileEntry.Manifest("- `$relativePath` (Skeleton Media)"))
                } else {
                    ProcessedFileEntry(relativePath, record, RenderedFileEntry.Manifest("- `$relativePath` (Binary)"))
                }
            }

            val stamp = contextState.getContentStamp(file, level)
            val cachedHash = contextState.getCachedHash(file, level, stamp)
            if (cachedHash != null && previousRecord?.level == level && previousRecord.hash == cachedHash) {
                return ProcessedFileEntry(
                    relativePath = relativePath,
                    record = FileStateRecord(level, cachedHash, wasDeduped = true),
                    rendered = null
                )
            }

            val extractedText = extractTextContent(project, file, level)
            val currentHash = contextState.cacheContentHash(
                file = file,
                level = level,
                content = extractedText ?: "OMITTED_NON_CODE_SKELETON",
                stamp = stamp
            )
            val isDeduped = previousRecord?.level == level && previousRecord.hash == currentHash
            val record = FileStateRecord(level, currentHash, wasDeduped = isDeduped)
            if (isDeduped) {
                return ProcessedFileEntry(relativePath, record, rendered = null)
            }

            val rendered = if (level != ContextLevel.COMPLETE && extractedText == null) {
                RenderedFileEntry.Manifest("- `$relativePath` (Skeleton)")
            } else if (extractedText != null) {
                val levelTag = if (level == ContextLevel.COMPLETE) "" else " (Skeleton)"
                val fence = fenceFor(extractedText)
                RenderedFileEntry.Section(
                    "### \uD83D\uDCC4 `$relativePath`$levelTag\n$fence${getMarkdownLang(extension)}\n$extractedText\n$fence\n"
                )
            } else {
                null
            }
            ProcessedFileEntry(relativePath, record, rendered)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val levelTag = if (level == ContextLevel.COMPLETE) "" else " (Skeleton)"
            ProcessedFileEntry(
                relativePath = relativePath,
                record = null,
                rendered = RenderedFileEntry.Section(
                    "### \uD83D\uDCC4 `$relativePath`$levelTag\n```${getMarkdownLang(extension)}\n// Error reading file: ${e.message}\n```\n"
                )
            )
        }
    }

    private data class ProcessedFileEntry(
        val relativePath: String,
        val record: FileStateRecord?,
        val rendered: RenderedFileEntry?
    )

    private sealed interface RenderedFileEntry {
        data class Section(val markdown: String, val attachment: AiAttachment? = null) : RenderedFileEntry
        data class Manifest(val line: String) : RenderedFileEntry
    }

    internal fun fenceFor(content: String): String {
        var maxRun = 0
        var currentRun = 0
        for (ch in content) {
            if (ch == '`') {
                currentRun++
                if (currentRun > maxRun) maxRun = currentRun
            } else {
                currentRun = 0
            }
        }
        return "`".repeat(maxOf(3, maxRun + 1))
    }

    internal fun getMarkdownLang(extension: String): String {
        return when (extension) {
            "kt", "kts" -> "kotlin"
            "java" -> "java"
            "xml", "svg" -> "xml"
            "json", "jsonc" -> "json"
            "md", "markdown" -> "markdown"
            "gradle", "groovy" -> "groovy"
            "yaml", "yml" -> "yaml"
            "toml" -> "toml"
            "ini", "cfg", "conf", "properties" -> "properties"
            "sh", "bash", "zsh" -> "bash"
            "bat", "cmd" -> "bat"
            "ps1" -> "powershell"
            "py" -> "python"
            "js", "mjs", "cjs" -> "javascript"
            "jsx" -> "jsx"
            "ts", "mts", "cts" -> "typescript"
            "tsx" -> "tsx"
            "vue" -> "vue"
            "html", "htm" -> "html"
            "css" -> "css"
            "scss" -> "scss"
            "sass" -> "sass"
            "less" -> "less"
            "sql" -> "sql"
            "rs" -> "rust"
            "go" -> "go"
            "swift" -> "swift"
            "dart" -> "dart"
            "c", "h" -> "c"
            "cpp", "cc", "cxx", "hpp", "hh" -> "cpp"
            "cs" -> "csharp"
            "rb" -> "ruby"
            "php" -> "php"
            "graphql", "gql" -> "graphql"
            "proto" -> "protobuf"
            "dockerfile" -> "dockerfile"
            else -> ""
        }
    }
}