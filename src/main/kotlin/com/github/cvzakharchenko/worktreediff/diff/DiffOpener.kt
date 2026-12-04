package com.github.cvzakharchenko.worktreediff.diff

import com.github.cvzakharchenko.worktreediff.git.FileComparison
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.DiffRequestSelectionChain
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.impl.CacheDiffRequestChainProcessor
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.ListSelection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path

@Service(Service.Level.PROJECT)
class DiffOpener(
    private val project: Project,
) {
    private var currentDiffFile: TrackingChainDiffVirtualFile? = null

    fun open(
        entries: List<FileComparison>,
        selectedIndex: Int,
        onSelectedEntryChanged: (String) -> Unit,
    ) {
        if (entries.isEmpty() || selectedIndex !in entries.indices) {
            return
        }

        val existingFile = currentDiffFile
        val existingProcessor = existingFile?.currentProcessor
        if (existingFile != null &&
            existingProcessor != null &&
            existingFile.worktreeChain.hasOrder(entries)
        ) {
            // Regrouping can change the file's index before the deferred click runs.
            val selectedRequest = existingFile.worktreeChain.requests[selectedIndex]
            // Defer the editor interaction so any pending VFS document reloads drain
            // first. Opening synchronously inside the tree-selection event can let a
            // reloadFromDisk interleave with the editor's soft-wrap recalculation and
            // trip the platform "race condition at soft wraps recalculation" assertion.
            runLaterOnEdt {
                if (currentDiffFile !== existingFile || existingProcessor.isDisposed) {
                    return@runLaterOnEdt
                }
                runWithWriteIntent {
                    existingProcessor.setCurrentRequest(existingFile.worktreeChain.requests.indexOf(selectedRequest))
                }
                FileEditorManager.getInstance(project).openFile(existingFile, false)
            }
            return
        }

        existingFile?.let {
            FileEditorManager.getInstance(project).closeFile(it)
        }

        val diffFile = TrackingChainDiffVirtualFile(
            worktreeChain = WorktreeDiffChain(project, entries, selectedIndex),
            onSelectedEntryChanged = onSelectedEntryChanged,
            onClosed = { file ->
                if (currentDiffFile === file) {
                    currentDiffFile = null
                }
            },
        )

        currentDiffFile = diffFile
        onSelectedEntryChanged(entries[selectedIndex].relativePath)
        runLaterOnEdt {
            if (currentDiffFile !== diffFile) {
                return@runLaterOnEdt
            }
            FileEditorManager.getInstance(project).openFile(diffFile, false)
        }
    }

    fun updateOrder(entries: List<FileComparison>) {
        currentDiffFile?.updateOrder(entries)
    }

    private fun runLaterOnEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                action()
            }
        }
    }

    fun notifyEntriesChanged(relativePaths: Set<String>) {
        if (relativePaths.isEmpty()) {
            return
        }
        currentDiffFile?.notifyEntriesChanged(relativePaths)
    }
}

private fun runWithWriteIntent(action: () -> Unit) {
    WriteIntentReadAction.run { action() }
}

private data class DiffEntrySignature(
    val relativePath: String,
    val leftPath: Path,
    val rightPath: Path,
) {
    constructor(entry: FileComparison) : this(
        relativePath = entry.relativePath,
        leftPath = entry.leftPath.toAbsolutePath().normalize(),
        rightPath = entry.rightPath.toAbsolutePath().normalize(),
    )
}

internal class WorktreeDiffChain(
    project: Project,
    entries: List<FileComparison>,
    selectedIndex: Int,
) : UserDataHolderBase(), DiffRequestSelectionChain {
    private val producersByFile = entries.associate {
        DiffEntrySignature(it) to WorktreeDiffRequestProducer(project, it)
    }
    private var selection = ListSelection.createAt(producersByFile.values.toList(), selectedIndex)

    override fun getListSelection(): ListSelection<WorktreeDiffRequestProducer> = selection
    override fun getRequests(): List<WorktreeDiffRequestProducer> = selection.list

    fun hasOrder(entries: List<FileComparison>): Boolean = producersInOrder(entries) == selection.list

    fun reorder(entries: List<FileComparison>, activeRequest: WorktreeDiffRequestProducer = requests[index]): Boolean {
        val ordered = producersInOrder(entries) ?: return false
        if (ordered == selection.list || ordered.toSet().size != ordered.size) return false
        // Navigation reads this list on demand. Reusing the producers keeps loaded diff requests cached.
        selection = ListSelection.create(ordered, activeRequest)
        return true
    }

    private fun producersInOrder(entries: List<FileComparison>): List<WorktreeDiffRequestProducer>? {
        if (entries.size != producersByFile.size) return null
        return entries.map { producersByFile[DiffEntrySignature(it)] ?: return null }
    }
}

internal class WorktreeDiffRequestProducer(
    private val project: Project,
    val entry: FileComparison,
) : DiffRequestProducer {

    override fun getName(): String = entry.relativePath

    override fun process(
        context: UserDataHolder,
        indicator: ProgressIndicator,
    ): DiffRequest =
        SimpleDiffRequest(
            entry.relativePath,
            contentFor(entry.leftPath),
            contentFor(entry.rightPath),
            "Current worktree",
            "Selected worktree",
        )

    private fun contentFor(path: Path): DiffContent {
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        return if (virtualFile != null && virtualFile.isValid && !virtualFile.isDirectory) {
            DiffContentFactory.getInstance().create(project, virtualFile)
        } else {
            DiffContentFactory.getInstance().createEmpty()
        }
    }
}

internal class TrackingChainDiffVirtualFile(
    val worktreeChain: WorktreeDiffChain,
    private val onSelectedEntryChanged: (String) -> Unit,
    private val onClosed: (TrackingChainDiffVirtualFile) -> Unit,
) : ChainDiffVirtualFile(worktreeChain, "Worktree Diff") {
    private val processors = mutableListOf<WorktreeDiffProcessor>()
    val currentProcessor: WorktreeDiffProcessor? get() = processors.lastOrNull()

    override fun createProcessor(project: Project): WorktreeDiffProcessor {
        val processor = WorktreeDiffProcessor(
            project = project,
            chain = worktreeChain,
            onSelectedEntryChanged = onSelectedEntryChanged,
            onDisposed = {
                processors.remove(it)
                if (processors.isEmpty()) onClosed(this)
            },
        )
        processors.add(processor)
        return processor
    }

    fun updateOrder(entries: List<FileComparison>) {
        // Split editors share the chain, but each processor has its own cursor.
        val activeRequests = processors.associateWith { it.activeProducer }
        val active = activeRequests.values.lastOrNull() ?: worktreeChain.requests[worktreeChain.index]
        if (worktreeChain.reorder(entries, active)) {
            runWithWriteIntent {
                for ((processor, request) in activeRequests) {
                    processor.restoreActiveProducer(request)
                }
            }
        }
    }

    fun notifyEntriesChanged(relativePaths: Set<String>) {
        processors.forEach { it.notifyEntriesChanged(relativePaths) }
    }
}

internal class WorktreeDiffProcessor(
    project: Project,
    private val chain: WorktreeDiffChain,
    private val onSelectedEntryChanged: (String) -> Unit,
    private val onDisposed: (WorktreeDiffProcessor) -> Unit,
) : CacheDiffRequestChainProcessor(project, chain) {

    val activeProducer: WorktreeDiffRequestProducer get() = currentRequestProvider as WorktreeDiffRequestProducer

    override fun dispose() {
        onDisposed(this)
        super.dispose()
    }

    override fun setCurrentRequest(index: Int) {
        if (index !in chain.requests.indices) {
            return
        }

        super.setCurrentRequest(index)
        notifyCurrentEntry()
    }

    override fun goToNextChange(fromDifferences: Boolean) {
        if (!hasNextChange(fromDifferences)) return
        super.goToNextChange(fromDifferences)
        notifyCurrentEntry()
    }

    override fun goToPrevChange(fromDifferences: Boolean) {
        if (!hasPrevChange(fromDifferences)) return
        super.goToPrevChange(fromDifferences)
        notifyCurrentEntry()
    }

    fun restoreActiveProducer(request: WorktreeDiffRequestProducer) {
        super.setCurrentRequest(chain.requests.indexOf(request))
    }

    fun notifyEntriesChanged(relativePaths: Set<String>) {
        if (chain.requests.none { it.entry.relativePath in relativePaths }) {
            return
        }

        ApplicationManager.getApplication().invokeLater {
            if (isDisposed) {
                return@invokeLater
            }
            runWithWriteIntent {
                dropCaches()
                updateRequest(true)
            }
        }
    }

    private fun notifyCurrentEntry() {
        onSelectedEntryChanged(activeProducer.entry.relativePath)
    }
}
