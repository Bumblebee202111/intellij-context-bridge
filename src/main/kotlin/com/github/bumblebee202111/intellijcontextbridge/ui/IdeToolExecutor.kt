package com.github.bumblebee202111.intellijcontextbridge.ui

import com.github.bumblebee202111.intellijcontextbridge.parser.AnchoredPatchApplier
import com.github.bumblebee202111.intellijcontextbridge.parser.DeleteFileTool
import com.github.bumblebee202111.intellijcontextbridge.parser.EditFileTool
import com.github.bumblebee202111.intellijcontextbridge.parser.PatchApplyResult
import com.github.bumblebee202111.intellijcontextbridge.parser.RenameFileTool
import com.github.bumblebee202111.intellijcontextbridge.state.ContextState
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContextEx
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.DiffRequestChain
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.simple.SimpleDiffChange
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUtil
import com.intellij.diff.util.Side
import com.intellij.history.LocalHistory
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.refactoring.rename.RenameProcessor
import com.intellij.refactoring.safeDelete.SafeDeleteHandler
import kotlinx.coroutines.launch
import java.awt.Component
import java.awt.Point
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent

enum class EditApplyStatus {
    PENDING, VIEWED, PARTIAL, APPLIED
}

data class EditReviewItem(
    val key: String,
    val tool: EditFileTool
)

object IdeToolExecutor {

    private val labeledTurns = ConcurrentHashMap.newKeySet<String>()
    private val historyTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    private data class ResolvedEditTarget(
        val virtualFile: VirtualFile?,
        val targetFile: File?,
        val fileType: FileType,
        val document: Document?
    )

    private enum class CreateFileOutcome {
        CREATED, ALREADY_EXISTS, FAILED
    }

    private class RequestApplyTracker(
        private val onStatusChanged: (EditApplyStatus) -> Unit
    ) {
        private var initialChangeCount: Int? = null
        private var lastReported: EditApplyStatus = EditApplyStatus.VIEWED

        fun report(status: EditApplyStatus) {
            if (status.ordinal > lastReported.ordinal) {
                lastReported = status
                onStatusChanged(status)
            }
        }

        fun observeApplicableChanges(applicableCount: Int) {
            val initial = initialChangeCount
            if (initial == null) {
                if (applicableCount > 0) {
                    initialChangeCount = applicableCount
                }
                return
            }
            if (applicableCount == 0) {
                report(EditApplyStatus.APPLIED)
            } else if (applicableCount < initial) {
                report(EditApplyStatus.PARTIAL)
            }
        }
    }

    private class EditDiffRequestChain(
        private val initialIndex: Int,
        private val producers: List<DiffRequestProducer>
    ) : UserDataHolderBase(), DiffRequestChain {
        override fun getRequests(): List<DiffRequestProducer> = producers
        override fun getIndex(): Int = initialIndex
    }

    fun openEditDiffChain(
        project: Project,
        contextState: ContextState,
        turnId: String,
        items: List<EditReviewItem>,
        initialIndex: Int = 0,
        onStatusChanged: (key: String, status: EditApplyStatus) -> Unit = { _, _ -> }
    ) {
        if (items.isEmpty()) return
        val safeInitialIndex = initialIndex.coerceIn(0, items.lastIndex)

        val producers = items.mapIndexed { itemIndex, item ->
            val hasNext = items.size > 1 && itemIndex < items.lastIndex
            object : DiffRequestProducer {
                override fun getName(): String = item.tool.filePath

                override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
                    val resolved = ReadAction.compute<ResolvedEditTarget, RuntimeException> {
                        indicator.checkCanceled()
                        resolveEditTarget(project, contextState, item.tool)
                    }
                    return buildEditDiffRequest(
                        project = project,
                        turnId = turnId,
                        item = item,
                        hasNext = hasNext,
                        resolved = resolved,
                        onStatusChanged = { status -> onStatusChanged(item.key, status) }
                    )
                }
            }
        }

        val chain = EditDiffRequestChain(safeInitialIndex, producers)
        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)
    }

    private fun resolveEditTarget(
        project: Project,
        contextState: ContextState,
        tool: EditFileTool
    ): ResolvedEditTarget {
        val vf = contextState.resolveFile(tool.filePath)
        val targetFile = if (vf != null) {
            File(vf.path)
        } else {
            val rawFile = File(tool.filePath)
            if (rawFile.isAbsolute) {
                rawFile
            } else {
                project.guessProjectDir()?.path?.let { File(it, tool.filePath) }
            }
        }
        val fileType = vf?.fileType ?: FileTypeManager.getInstance().getFileTypeByExtension(tool.language)
        val document = vf?.let { FileDocumentManager.getInstance().getDocument(it) }
        return ResolvedEditTarget(vf, targetFile, fileType, document)
    }

    private fun buildEditDiffRequest(
        project: Project,
        turnId: String,
        item: EditReviewItem,
        hasNext: Boolean,
        resolved: ResolvedEditTarget,
        onStatusChanged: (EditApplyStatus) -> Unit
    ): DiffRequest {
        val tool = item.tool
        val diffContentFactory = DiffContentFactory.getInstance()

        val document = resolved.document
        val originalText = ReadAction.compute<String, RuntimeException> { document?.text.orEmpty() }
        val patchResult = AnchoredPatchApplier.apply(originalText, tool.code)
        val isCompleteDiff = patchResult is PatchApplyResult.Complete
        val rightText = when (patchResult) {
            is PatchApplyResult.Complete -> patchResult.content
            is PatchApplyResult.Fallback -> patchResult.rawContent
        }
        val rightTitle = when (patchResult) {
            is PatchApplyResult.Complete -> "AI Proposed"
            is PatchApplyResult.Fallback -> "AI Snippet (Partial)"
        }
        val rightContent = diffContentFactory.create(project, rightText, resolved.fileType)

        val tracker = RequestApplyTracker(onStatusChanged)

        if (resolved.virtualFile == null || document == null) {
            onStatusChanged(EditApplyStatus.VIEWED)

            val leftContent = diffContentFactory.create(project, "", resolved.fileType).apply {
                putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
            }
            val title = if (tool.explanation.isNotBlank()) {
                "Create AI File: ${tool.filePath} - ${tool.explanation}"
            } else {
                "Create AI File: ${tool.filePath}"
            }
            val request = SimpleDiffRequest(title, leftContent, rightContent, "New File (Not Created)", rightTitle)
            val contextActions = buildList {
                add(
                    createNewFileAction(
                        project = project,
                        turnId = turnId,
                        filePath = tool.filePath,
                        targetFile = resolved.targetFile,
                        contentToWrite = rightText,
                        tracker = tracker,
                        advanceNext = false
                    )
                )
                if (hasNext) {
                    add(
                        createNewFileAction(
                            project = project,
                            turnId = turnId,
                            filePath = tool.filePath,
                            targetFile = resolved.targetFile,
                            contentToWrite = rightText,
                            tracker = tracker,
                            advanceNext = true
                        )
                    )
                }
            }
            request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, contextActions)
            return request
        }

        if (isCompleteDiff && originalText == rightText) {
            tracker.report(EditApplyStatus.APPLIED)
        } else {
            onStatusChanged(EditApplyStatus.VIEWED)
        }

        val leftContent = diffContentFactory.create(project, document)
        val title = if (tool.explanation.isNotBlank()) {
            "Apply AI Edit: ${tool.filePath} - ${tool.explanation}"
        } else {
            "Apply AI Edit: ${tool.filePath}"
        }
        val request = SimpleDiffRequest(title, leftContent, rightContent, "Local Code", rightTitle)
        val contextActions = buildList {
            if (isCompleteDiff) {
                add(
                    createAcceptAllChangesAction(
                        project = project,
                        turnId = turnId,
                        tracker = tracker,
                        advanceNext = false
                    )
                )
                if (hasNext) {
                    add(
                        createAcceptAllChangesAction(
                            project = project,
                            turnId = turnId,
                            tracker = tracker,
                            advanceNext = true
                        )
                    )
                }
            }
            add(
                createApplyVisibleChangesAction(
                    project = project,
                    turnId = turnId,
                    skipDividers = !isCompleteDiff,
                    tracker = tracker
                )
            )
        }
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, contextActions)
        return request
    }

    private fun createNewFileAction(
        project: Project,
        turnId: String,
        filePath: String,
        targetFile: File?,
        contentToWrite: String,
        tracker: RequestApplyTracker,
        advanceNext: Boolean
    ): AnAction {
        val text = if (advanceNext) "Create & Next" else "Create & Apply"
        val description = if (advanceNext) {
            "Create '$filePath' with the proposed content and move to the next file"
        } else {
            "Create '$filePath' with the proposed content"
        }
        val icon = if (advanceNext) AllIcons.Actions.Forward else AllIcons.General.Add

        return object : DumbAwareAction(text, description, icon) {
            init {
                templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer
                e.presentation.isVisible = viewer != null
                e.presentation.isEnabled = viewer != null && targetFile != null
            }

            override fun actionPerformed(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer ?: return
                val destination = targetFile ?: return

                when (createAndWriteNewFile(project, turnId, destination, contentToWrite)) {
                    CreateFileOutcome.CREATED -> {
                        tracker.report(EditApplyStatus.APPLIED)
                        if (advanceNext) {
                            advanceToNext(viewer, e)
                        } else {
                            (viewer.context as? DiffContextEx)?.reloadDiffRequest()
                        }
                    }
                    CreateFileOutcome.ALREADY_EXISTS -> {
                        (viewer.context as? DiffContextEx)?.reloadDiffRequest()
                    }
                    CreateFileOutcome.FAILED -> {
                        Messages.showErrorDialog(
                            project,
                            "Failed to create file: $filePath",
                            "Create File Error"
                        )
                    }
                }
            }
        }
    }

    private fun createAndWriteNewFile(
        project: Project,
        turnId: String,
        targetFile: File,
        contentToWrite: String
    ): CreateFileOutcome {
        val alreadyOnDisk = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(targetFile)
        if (alreadyOnDisk != null && alreadyOnDisk.exists()) {
            return CreateFileOutcome.ALREADY_EXISTS
        }

        ensureTurnHistoryLabel(project, turnId)

        var outcome = CreateFileOutcome.FAILED
        WriteCommandAction.runWriteCommandAction(project) {
            try {
                val parentFile = targetFile.parentFile ?: return@runWriteCommandAction
                val parentDir = VfsUtil.createDirectoryIfMissing(parentFile.absolutePath) ?: return@runWriteCommandAction
                if (parentDir.findChild(targetFile.name) != null) {
                    outcome = CreateFileOutcome.ALREADY_EXISTS
                    return@runWriteCommandAction
                }
                val vf = parentDir.createChildData(this, targetFile.name)
                val doc = FileDocumentManager.getInstance().getDocument(vf)
                if (doc != null) {
                    doc.setText(contentToWrite)
                    FileDocumentManager.getInstance().saveDocument(doc)
                } else {
                    VfsUtil.saveText(vf, contentToWrite)
                }
                outcome = CreateFileOutcome.CREATED
            } catch (ex: Exception) {
                thisLogger().error("Failed to create file: ${targetFile.path}", ex)
            }
        }
        return outcome
    }

    private fun createAcceptAllChangesAction(
        project: Project,
        turnId: String,
        tracker: RequestApplyTracker,
        advanceNext: Boolean
    ): AnAction {
        val baseText = if (advanceNext) "Accept & Next" else "Accept All"
        val description = if (advanceNext) {
            "Apply all proposed AI changes and move to the next file"
        } else {
            "Apply all proposed AI changes to the local file"
        }
        val icon = if (advanceNext) AllIcons.Actions.Forward else AllIcons.Diff.ApplyNotConflictsLeft

        return object : DumbAwareAction(baseText, description, icon) {
            init {
                templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer
                val canEdit = viewer != null && DiffUtil.isEditable(viewer.editor1)
                val changes = if (canEdit) getAllApplicableChanges(viewer) else emptyList()
                e.presentation.isVisible = canEdit
                e.presentation.isEnabled = changes.isNotEmpty()
                e.presentation.text = if (!advanceNext && changes.isNotEmpty()) {
                    "Accept All (${changes.size})"
                } else {
                    baseText
                }
            }

            override fun actionPerformed(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer ?: return
                if (!DiffUtil.isEditable(viewer.editor1)) return
                val changesToApply = getAllApplicableChanges(viewer)
                if (changesToApply.isEmpty()) return

                ensureTurnHistoryLabel(project, turnId)
                applyChanges(viewer, e.project ?: project, "Accept All AI Changes", changesToApply)
                tracker.report(EditApplyStatus.APPLIED)

                if (advanceNext) {
                    advanceToNext(viewer, e)
                }
            }
        }
    }

    private fun createApplyVisibleChangesAction(
        project: Project,
        turnId: String,
        skipDividers: Boolean,
        tracker: RequestApplyTracker
    ): AnAction {
        val description = if (skipDividers) {
            "Apply visible changes on the current screen, skipping omission dividers"
        } else {
            "Apply visible changes on the current screen"
        }

        return object : DumbAwareAction(
            "Apply Visible",
            description,
            AllIcons.Actions.Checked
        ) {
            init {
                templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer
                val canEdit = viewer != null && DiffUtil.isEditable(viewer.editor1)
                if (canEdit) {
                    val allApplicable = getAllApplicableChanges(viewer, skipDividers)
                    tracker.observeApplicableChanges(allApplicable.size)
                }
                val changes = if (canEdit) getApplicableVisibleChanges(viewer, skipDividers) else emptyList()
                e.presentation.isVisible = canEdit
                e.presentation.isEnabled = changes.isNotEmpty()
                e.presentation.text = if (changes.isNotEmpty()) "Apply Visible (${changes.size})" else "Apply Visible"
            }

            override fun actionPerformed(e: AnActionEvent) {
                val viewer = e.getData(DiffDataKeys.DIFF_VIEWER) as? SimpleDiffViewer ?: return
                if (!DiffUtil.isEditable(viewer.editor1)) return
                val totalApplicableBefore = getAllApplicableChanges(viewer, skipDividers).size
                val changesToApply = getApplicableVisibleChanges(viewer, skipDividers)
                if (changesToApply.isEmpty()) return

                ensureTurnHistoryLabel(project, turnId)
                applyChanges(viewer, e.project ?: project, "Apply Visible AI Changes", changesToApply)
                if (changesToApply.size >= totalApplicableBefore) {
                    tracker.report(EditApplyStatus.APPLIED)
                } else {
                    tracker.report(EditApplyStatus.PARTIAL)
                }
            }
        }
    }

    private fun advanceToNext(viewer: SimpleDiffViewer, e: AnActionEvent) {
        val nextAction = findNextChangeAction(viewer.component) ?: return
        val nextEvent = AnActionEvent.createEvent(
            nextAction,
            e.dataContext,
            null,
            e.place,
            e.uiKind,
            null
        )
        ActionUtil.performAction(nextAction, nextEvent)
    }

    private fun findNextChangeAction(startComponent: Component?): AnAction? {
        val templateAction = ActionManager.getInstance().getAction("Diff.NextChange") ?: return null
        val expectedText = templateAction.templatePresentation.text
        val expectedShortcuts = templateAction.shortcutSet.shortcuts

        var current: Component? = startComponent
        while (current != null) {
            if (current is JComponent) {
                val match = ActionUtil.getActions(current).firstOrNull { action ->
                    expectedText != null &&
                        action.templatePresentation.text == expectedText &&
                        action.shortcutSet.shortcuts.contentEquals(expectedShortcuts)
                }
                if (match != null) return match
            }
            current = current.parent
        }
        return templateAction
    }

    private fun ensureTurnHistoryLabel(project: Project, turnId: String) {
        val labelKey = "${project.locationHash}:$turnId"
        if (!labeledTurns.add(labelKey)) return
        val timestamp = LocalTime.now().format(historyTimeFormatter)
        runCatching {
            LocalHistory.getInstance().putSystemLabel(project, "Before Context Bridge edits ($timestamp)")
        }.onFailure {
            thisLogger().warn("Failed to stamp LocalHistory label", it)
        }
    }

    private fun applyChanges(
        viewer: SimpleDiffViewer,
        project: Project?,
        commandName: String,
        changes: List<SimpleDiffChange>
    ) {
        DiffUtil.executeWriteCommand(viewer.editor1.document, project, commandName) {
            for (change in changes.asReversed()) {
                if (change.isValid) {
                    viewer.replaceChange(change, Side.RIGHT)
                }
            }
        }
    }

    private fun getAllApplicableChanges(
        viewer: SimpleDiffViewer,
        skipDividers: Boolean = false
    ): List<SimpleDiffChange> {
        val rightDoc = viewer.editor2.document
        return viewer.diffChanges.filter { change ->
            change.isValid && (!skipDividers || !hasDividerLine(rightDoc, change))
        }
    }

    private fun getApplicableVisibleChanges(
        viewer: SimpleDiffViewer,
        skipDividers: Boolean
    ): List<SimpleDiffChange> {
        val allChanges = viewer.diffChanges
        if (allChanges.isEmpty()) return emptyList()

        val leftRange = getVisibleLineRange(viewer.editor1)
        val rightRange = getVisibleLineRange(viewer.editor2)
        val rightDoc = viewer.editor2.document

        return allChanges.filter { change ->
            change.isValid &&
                (!skipDividers || !hasDividerLine(rightDoc, change)) &&
                isChangeVisibleInViewport(change, leftRange, rightRange)
        }
    }

    private fun isChangeVisibleInViewport(
        change: SimpleDiffChange,
        leftVisible: IntRange,
        rightVisible: IntRange
    ): Boolean {
        return isRangeVisible(change.getStartLine(Side.LEFT), change.getEndLine(Side.LEFT), leftVisible) &&
            isRangeVisible(change.getStartLine(Side.RIGHT), change.getEndLine(Side.RIGHT), rightVisible)
    }

    private fun isRangeVisible(startLine: Int, endLine: Int, visible: IntRange): Boolean {
        val lastLine = if (endLine > startLine) endLine - 1 else startLine
        return (startLine >= visible.first && lastLine <= visible.last) ||
            (startLine <= visible.first && lastLine >= visible.last)
    }

    private fun getVisibleLineRange(editor: Editor): IntRange {
        val visibleArea = editor.scrollingModel.visibleArea
        if (visibleArea.height <= 0) return 0..editor.document.lineCount
        val startLine = editor.xyToLogicalPosition(Point(visibleArea.x, visibleArea.y)).line
        val bottomY = (visibleArea.y + visibleArea.height - 1).coerceAtLeast(visibleArea.y)
        val endLine = editor.xyToLogicalPosition(Point(visibleArea.x, bottomY)).line
        return startLine..endLine
    }

    private fun hasDividerLine(doc: Document, change: SimpleDiffChange): Boolean {
        val startLine = change.getStartLine(Side.RIGHT)
        val endLine = change.getEndLine(Side.RIGHT)
        for (line in startLine until endLine) {
            if (line < 0 || line >= doc.lineCount) continue
            if (AnchoredPatchApplier.isDividerLine(getLineText(doc, line))) return true
        }
        return false
    }

    private fun getLineText(doc: Document, line: Int): String {
        val startOffset = doc.getLineStartOffset(line)
        val endOffset = doc.getLineEndOffset(line)
        return doc.getText(TextRange(startOffset, endOffset))
    }

    fun executeDeleteTool(project: Project, contextState: ContextState, action: DeleteFileTool) {
        contextState.scope.launch {
            val psiFile = readAction {
                contextState.resolveFile(action.filePath)?.let { PsiManager.getInstance(project).findFile(it) }
            }
            ApplicationManager.getApplication().invokeLater({
                if (psiFile != null && psiFile.isValid) {
                    SafeDeleteHandler.invoke(project, arrayOf(psiFile), true)
                } else {
                    Messages.showErrorDialog("File not found: ${action.filePath}", "Delete Error")
                }
            }, ModalityState.nonModal())
        }
    }

    fun executeRenameTool(project: Project, contextState: ContextState, action: RenameFileTool) {
        contextState.scope.launch {
            val psiFile = readAction {
                contextState.resolveFile(action.sourcePath)?.let { PsiManager.getInstance(project).findFile(it) }
            }
            val targetName = File(action.targetPath).name
            ApplicationManager.getApplication().invokeLater({
                if (psiFile != null && psiFile.isValid) {
                    RenameProcessor(project, psiFile, targetName, false, false).run()
                } else {
                    Messages.showErrorDialog("Source file not found: ${action.sourcePath}", "Rename Error")
                }
            }, ModalityState.nonModal())
        }
    }
}