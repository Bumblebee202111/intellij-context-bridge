package com.github.bumblebee202111.intellijcontextbridge.ui

import com.github.bumblebee202111.intellijcontextbridge.context.core.PayloadGenerator
import com.github.bumblebee202111.intellijcontextbridge.state.ContextState
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.launch

class AddSelectionToContextBridgeAction : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        if (project == null || editor == null) {
            e.presentation.isEnabledAndVisible = false
            return
        }

        val hasSelection = editor.caretModel.allCarets.any { it.hasSelection() }
        val vf = FileDocumentManager.getInstance().getFile(editor.document) ?: e.getData(CommonDataKeys.VIRTUAL_FILE)
        val isLocalFile = vf != null && vf.isValid && vf.isInLocalFileSystem && !vf.isDirectory

        e.presentation.isEnabledAndVisible = hasSelection || isLocalFile
        e.presentation.text = if (hasSelection) {
            "Add Selection to Context Bridge"
        } else {
            "Mention File in Context Bridge"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val document = editor.document
        val vf = FileDocumentManager.getInstance().getFile(document) ?: e.getData(CommonDataKeys.VIRTUAL_FILE)
        val isLocalFile = vf != null && vf.isValid && vf.isInLocalFileSystem && !vf.isDirectory
        val selectionCarets = editor.caretModel.allCarets.filter { it.hasSelection() }
        val contextState = project.service<ContextState>()

        val isWholeFileSelection = selectionCarets.size == 1 &&
            selectionCarets[0].selectionStart == 0 &&
            selectionCarets[0].selectionEnd == document.textLength

        if (isLocalFile && (selectionCarets.isEmpty() || isWholeFileSelection)) {
            stageWholeFileAndMention(project, contextState, vf!!)
            return
        }

        if (selectionCarets.isEmpty()) return

        if (isLocalFile) {
            val mentionPath = contextState.getMentionPath(vf!!)
            if (!mentionPath.any { it.isWhitespace() }) {
                val tokens = selectionCarets.map { caret ->
                    val (startLine, endLine) = selectionLineRange(document, caret)
                    if (startLine == endLine) {
                        "@$mentionPath#L$startLine"
                    } else {
                        "@$mentionPath#L$startLine-$endLine"
                    }
                }.distinct().joinToString(" ")

                activateAndInsert(project, contextState, tokens)
                return
            }
        }

        val snippetText = buildInlineSnippets(contextState, document, vf, selectionCarets)
        if (snippetText.isNotEmpty()) {
            activateAndInsert(project, contextState, snippetText)
        }
    }

    private fun stageWholeFileAndMention(project: Project, contextState: ContextState, file: VirtualFile) {
        contextState.scope.launch {
            val mentionPath = readAction {
                contextState.ensureInitialized()
                contextState.addOrStageFiles(
                    files = listOf(file),
                    stage = true,
                    clearStaged = false,
                    promoteDirsToProjectRoot = true
                )
                contextState.getMentionPath(file)
            }
            contextState.notifyContextChanged()

            val token = if (mentionPath.any { it.isWhitespace() }) "" else "@$mentionPath"
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed) {
                    activateAndInsert(project, contextState, token)
                }
            }, ModalityState.nonModal())
        }
    }

    private fun activateAndInsert(project: Project, contextState: ContextState, text: String) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Context Bridge")
        if (toolWindow != null) {
            toolWindow.activate {
                if (text.isNotEmpty()) {
                    contextState.requestPromptInsert(text)
                }
            }
        } else if (text.isNotEmpty()) {
            contextState.requestPromptInsert(text)
        }
    }

    private fun selectionLineRange(document: Document, caret: Caret): Pair<Int, Int> {
        val startOffset = caret.selectionStart
        var endOffset = caret.selectionEnd
        if (endOffset > startOffset) {
            val endLineIdx = document.getLineNumber(endOffset)
            if (endOffset == document.getLineStartOffset(endLineIdx)) {
                endOffset -= 1
            }
        }
        val startLine = document.getLineNumber(startOffset) + 1
        val endLine = document.getLineNumber(endOffset).coerceAtLeast(startLine - 1) + 1
        return startLine to endLine
    }

    private fun buildInlineSnippets(
        contextState: ContextState,
        document: Document,
        vf: VirtualFile?,
        carets: List<Caret>
    ): String {
        val displayPath = vf?.let {
            if (it.isInLocalFileSystem) contextState.getRelativePath(it) else it.name
        }
        val lang = PayloadGenerator.getMarkdownLang(vf?.extension?.lowercase() ?: "")

        return carets.mapNotNull { caret ->
            val selected = caret.selectedText?.trimEnd('\r', '\n') ?: return@mapNotNull null
            if (selected.isEmpty()) return@mapNotNull null
            val (startLine, endLine) = selectionLineRange(document, caret)
            val rangeLabel = if (startLine == endLine) "L$startLine" else "L$startLine-$endLine"
            val fence = PayloadGenerator.fenceFor(selected)
            if (displayPath != null) {
                "`$displayPath` ($rangeLabel):\n$fence$lang\n$selected\n$fence"
            } else {
                "$fence$lang\n$selected\n$fence"
            }
        }.joinToString("\n\n")
    }
}