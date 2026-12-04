package com.github.cvzakharchenko.worktreediff.toolWindow

import com.github.cvzakharchenko.worktreediff.diff.TrackingChainDiffVirtualFile
import com.github.cvzakharchenko.worktreediff.diff.WorktreeDiffChain
import com.github.cvzakharchenko.worktreediff.git.FileComparison
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CustomizedDataContext
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserNode
import com.intellij.openapi.vcs.changes.ui.ChangesGroupingSupport
import com.intellij.openapi.vcs.changes.ui.ChangesListView
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.nio.file.Path

class ComparisonTreePanelTest : BasePlatformTestCase() {
    private val directory = "engine/plugins/plugin_network/src/plugin_network"
    private val journal = "$directory/replication/journal"
    private val treeOrder = listOf(
        "$journal/baseline_cache.cpp",
        "$journal/baseline_cache.hpp",
        "$journal/entity_journal_updater.cpp",
        "$directory/replication/client_recreate_system.cpp",
        "$directory/replication.cpp",
        "$directory/replication.hpp",
        "plan.md",
    )

    fun testNavigationFollowsTreeAcrossGroupingChanges() {
        var openFile: TrackingChainDiffVirtualFile? = null
        val panel = ComparisonTreePanel(project, { fail("Unexpected diff open") }) { entries ->
            openFile?.updateOrder(entries)
        }
        val tree = checkNotNull(UIUtil.findComponentOfType(panel.component, ChangesListView::class.java))
        tree.groupingSupport.setGroupingKeys(listOf(ChangesGroupingSupport.DIRECTORY_GROUPING))
        val input = treeOrder.sorted().map(::comparison)
        panel.setEntries(input)

        assertEquals(treeOrder, panel.entriesInTreeOrder.map { it.relativePath })
        panel.selectEntry(treeOrder.first())
        val journalFile = checkNotNull(tree.selectionPath)
        val diff = WorktreeDiffChain(project, panel.entriesInTreeOrder, panel.selectedEntryIndex())
        val file = TrackingChainDiffVirtualFile(diff, panel::selectEntry) {}
        openFile = file
        val split = file.createProcessor(project)
        Disposer.register(testRootDisposable, split)
        split.setCurrentRequest(treeOrder.indexOf("plan.md"))
        val splitRequest = split.activeProducer
        val viewer = file.createProcessor(project)
        Disposer.register(testRootDisposable, viewer)
        val activePath = "$directory/replication.cpp"
        val activeIndex = treeOrder.indexOf(activePath)
        viewer.setCurrentRequest(activeIndex)
        assertEquals(activeIndex, panel.selectedEntryIndex())
        val activeRequest = diff.requests[activeIndex]

        tree.collapsePath(journalFile.parentPath)
        assertFalse(tree.isVisible(journalFile))
        assertEquals(treeOrder, panel.entriesInTreeOrder.map { it.relativePath })
        assertEquals(treeOrder, diff.requests.map { it.name })
        tree.groupingSupport.set(ChangesGroupingSupport.DIRECTORY_GROUPING, false)

        val entriesByPath = input.associateBy { it.leftPath }
        val flatRows = (0 until tree.rowCount).mapNotNull { row ->
            val node = tree.getPathForRow(row).lastPathComponent as ChangesBrowserNode<*>
            val path = node.userObject as? FilePath ?: return@mapNotNull null
            entriesByPath[path.ioFile.toPath()]?.relativePath
        }
        assertEquals(treeOrder.toSet(), flatRows.toSet())
        assertFalse(treeOrder == flatRows)
        assertEquals(flatRows, diff.requests.map { it.name })
        assertSame(activeRequest, diff.requests[diff.index])
        assertSame(activeRequest, viewer.activeProducer)
        assertSame(splitRequest, split.activeProducer)
        assertEquals(-1, panel.selectedEntryIndex())
        val diffPanel = checkNotNull(
            UIUtil.findComponentOfType(viewer.component, DiffRequestProcessor.MyPanel::class.java),
        )
        val context = CustomizedDataContext.withSnapshot(DataContext.EMPTY_CONTEXT, diffPanel::uiDataSnapshot)
        val actions = ActionManager.getInstance()
        actions.getAction("Diff.NextChange").actionPerformed(TestActionEvent.createTestEvent(context))
        assertEquals(flatRows[diff.index + 1], viewer.activeProducer.name)
        assertEquals(diff.index + 1, panel.selectedEntryIndex())
        actions.getAction("Diff.PrevChange").actionPerformed(TestActionEvent.createTestEvent(context))
        assertSame(activeRequest, viewer.activeProducer)
        assertEquals(flatRows.indexOf(activePath), panel.selectedEntryIndex())
    }

    fun testReorderingPreservesActiveFileAfterNavigation() {
        val entries = treeOrder.map(::comparison)
        val diff = WorktreeDiffChain(project, entries, 0)
        val activeRequest = diff.requests[2]
        assertTrue(diff.reorder(entries.reversed(), activeRequest))
        assertSame(activeRequest, diff.requests[diff.index])
        assertTrue(diff.hasOrder(entries.reversed()))

        val otherWorktree = entries.map { it.copy(rightPath = it.rightPath.resolveSibling("another-file")) }
        assertFalse(diff.reorder(otherWorktree, activeRequest))
        assertFalse(diff.reorder(entries.drop(1), activeRequest))
        assertTrue(diff.hasOrder(entries.reversed()))
    }

    fun testReorderRejectsDuplicateThatWouldDropTheSelectedFile() {
        val entries = listOf("a.cpp", "b.cpp", "c.cpp").map(::comparison)
        val chain = WorktreeDiffChain(project, entries, 1)
        val originalRequests = chain.requests

        assertFalse(chain.reorder(listOf(entries[0], entries[0], entries[2])))
        assertEquals(originalRequests, chain.requests)
        assertSame(originalRequests[1], chain.requests[chain.index])
    }

    fun testRegroupBeforeFirstEditorOpensKeepsSelectedFile() {
        val entries = treeOrder.map(::comparison)
        val chain = WorktreeDiffChain(project, entries, 1)
        val selected = chain.requests[chain.index]
        val file = TrackingChainDiffVirtualFile(chain, { fail("Unexpected selection change") }) {}

        file.updateOrder(entries.reversed())
        assertNull(file.currentProcessor)
        assertEquals(treeOrder.reversed(), chain.requests.map { it.name })
        val viewer = file.createProcessor(project)
        Disposer.register(testRootDisposable, viewer)
        assertSame(selected, viewer.activeProducer)
    }

    private fun comparison(path: String): FileComparison {
        val root = Path.of(System.getProperty("java.io.tmpdir"))
        return FileComparison(
            relativePath = path,
            leftPath = root.resolve("left").resolve(path),
            rightPath = root.resolve("right").resolve(path),
            leftExists = false,
            rightExists = true,
            headChanged = true,
            leftLocallyChanged = false,
            rightLocallyChanged = false,
        )
    }
}
