/*
 * Copyright (c) 2017. tangzx(love.tangzx@qq.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.tang.intellij.lua.debugger.luaunit

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.SMTRunnerEventsAdapter
import com.intellij.execution.testframework.sm.runner.SMTRunnerEventsListener
import com.intellij.execution.testframework.sm.runner.states.TestStateInfo
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A failing case as the console saw it. */
data class LuaUnitFailure(val suite: String, val caseName: String)

/**
 * One suite: a test file, its Lua process and the nodes of its cases.
 */
class LuaUnitSuite(
    val section: String?,
    val file: Path,
    val displayName: String,
    val cases: List<LuaUnitNode.Case>,
    /** The LuaUnit `--pattern`; null runs every case of the file. */
    val pattern: String?,
    /**
     * Exact case names to run (a rerun of the failed ones). `--pattern` is a
     * Lua pattern with no alternation, so a list of names cannot be squeezed
     * into one; the runner takes them one by one.
     */
    val caseNames: List<String> = emptyList()
) {
    /** Stable identity of the suite (its display name), used as the node key. */
    val key: String get() = displayName

    @Volatile
    var proxy: SMTestProxy? = null
}

/**
 * The test console of one LuaUnit configuration run.
 *
 * <p>Every suite — a test file — is a separate Lua process. They all start at
 * once and feed this one tree; the first one is the root process of the console
 * (that is what makes the platform create the tree, its toolbar and the
 * counters), the others feed the same tree through their nodes.
 *
 * <p>The tree is built from discovery (section → file → case) when the platform
 * reports the console's root proxy, so a red case is one click from its
 * declaration; case nodes are updated live as the suites report. A failure
 * carries the two compared values as a comparison failure, which the console
 * renders as the click-to-diff pair.
 *
 * <p>A case's output — including the `at fixture(path:line)` frames of the files
 * it opened — is printed into the case node, the way a JVM test runner does it.
 */
class LuaUnitTestConsole(
    private val configuration: LuaUnitRunConfiguration,
    private val properties: com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties,
    private val debug: Boolean,
    private val tree: LuaUnitNode.Root,
    private val suites: List<LuaUnitSuite>
) {

    private val lock = Any()

    /**
     * The events that arrived before the tree was built. The suite processes
     * start (and report their first cases) before the platform reports the
     * console's root proxy, so the tree may not exist yet; the events are
     * kept here and replayed on the nodes IN THEIR ARRIVAL ORDER. They used
     * to sit in three buffers replayed states-first, and a case that finished
     * before the tree was built got its green "PASSED" printed above its own
     * output — the marker belongs under it.
     */
    private val journal = ArrayList<() -> Unit>()

    private val caseProxies = ConcurrentHashMap<String, SMTestProxy>()

    /**
     * The tree node of every finished case, by [LuaUnitRunIndex.CaseResult.key]:
     * the editor's "this is the case I look at" choice selects the node in the
     * tests tree (see [selectCase]).
     */
    private val caseNodes = ConcurrentHashMap<String, SMTestProxy>()

    /**
     * The reverse of [caseNodes]: a double click on a tree node asks for the
     * state captured for the case of that node.
     */
    private val caseKeys = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<SMTestProxy, String>()
    )

    /**
     * The records this run reported, by key. The click on a case of this tab
     * must keep working after another run started: the project index drops the
     * records of the previous run (a fresh run repaints the editor), while the
     * tab that is still open stays clickable.
     */
    private val caseRecords = java.util.concurrent.ConcurrentHashMap<String, LuaUnitRunIndex.CaseResult>()

    /**
     * The tree text of a case: its own name and the description the tree shows
     * grey to the right of it. The proxy keeps the name WITH the description in
     * parentheses — the tests tree's speed search matches that text — while the
     * renderer paints the two parts apart (see [LuaUnitHiddenIgnoredRenderer]).
     */
    private val caseTexts = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<SMTestProxy, LuaUnitHiddenIgnoredRenderer.CaseText>()
    )

    /**
     * The output of the run as one log, chunk by chunk in arrival order. The
     * tests tree shows the output of a node, one node at a time; the state
     * window needs the whole log, and this is where it comes from.
     */
    private val runLog = StringBuilder()

    /**
     * The output of every case of the run, chunk by chunk with its stream:
     * the state window shows the log of the case it belongs to, coloured the
     * way the run's console colours it.
     */
    private val caseLogs = java.util.concurrent.ConcurrentHashMap<String, MutableList<Pair<String, Boolean>>>()

    /** The case whose output came last: a stray traceback belongs to it. */
    @Volatile
    private var lastCaseName: String? = null

    /** The case a traceback without a name is being attached to. */
    @Volatile
    private var traceTarget: String? = null

    /** How many output chunks the run has printed; the log speaks of a few. */
    private val outputChunkCount = java.util.concurrent.atomic.AtomicInteger()

    @Volatile
    private var root: SMTestProxy.SMRootTestProxy? = null

    /** The group nodes (manifest sections), closed when every suite is done. */
    private val sectionProxies = ArrayList<SMTestProxy>()

    /**
     * The suite-table nodes of the files that hold more than one suite
     * (`ABCGroup`, `Tests`, ...), closed with the sections.
     */
    private val classProxies = ArrayList<SMTestProxy>()

    /** How many suite processes have reported their end. */
    private var finishedSuites = 0

    /** When each running case started, to give the node its duration. */
    private val caseStarts = ConcurrentHashMap<String, Long>()

    lateinit var consoleView: SMTRunnerConsoleView
        private set

    /** The failed cases of the run, in the order they failed. */
    val failures: MutableList<LuaUnitFailure> = java.util.Collections.synchronizedList(ArrayList())

    /**
     * The case nodes that reported their end (green or red): a case that has
     * merely started, or has not started at all, counts as "running" — never
     * as "passed" — in the counters of its groups.
     */
    private val finishedCases: MutableSet<SMTestProxy> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /**
     * The cases of this run, as the editor integrations will see them: where
     * each case is declared, how it ended and the files it opened. Published
     * into [LuaUnitRunIndex] once every suite is over — a file of the project
     * must not flash green from the first case of a run still going.
     */
    private val runResults = LinkedHashMap<String, LuaUnitRunIndex.CaseResult>()

    /**
     * Publishes the cases the run has finished so far, at most once a second:
     * a long run must show its failures as they come, not keep the editor
     * silent until the last suite is over. The alarm coalesces the events of
     * a fast suite into one publish.
     */
    private val publishAlarm = com.intellij.util.Alarm(
        com.intellij.util.Alarm.ThreadToUse.POOLED_THREAD, configuration.project
    )

    /** True once a portion of this run has been published. */
    private var progressPublished = false

    /** Port of the mobdebug server under Debug, null otherwise. */
    @Volatile
    var debugPort: Int? = null

    /** The console with the summary line; set by the run state before the tree is built. */
    @Volatile
    var environment: com.intellij.execution.runners.ExecutionEnvironment? = null

    /** The group nodes (sections, suite tables, suite files) with their plain label, for the counters. */
    private val groupLabels = LinkedHashMap<SMTestProxy, String>()

    /** A suite (file) node -> the file's path from the project root, what
      * Cmd+C on the node puts on the clipboard (no ":1" line suffix). */
    private val suiteNodePaths = LinkedHashMap<SMTestProxy, String>()

    /** The tests trees of the view (a debug tab keeps its own), found once. */
    private val testTrees =
        ArrayList<com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView>()

    /**
     * The "(3 passed, 1 failed, 2 ignored)" of a group. A category is shown
     * when the tree shows it (the failed tests have no filter of their own); a
     * zero block is dropped. A case that has not finished yet is not counted
     * at all: the group's number moves only with the results. A group with
     * nothing to count yet (the run has just started) has no parentheses at
     * all — "(0)" would read as a result.
     */
    private fun countSuffix(node: SMTestProxy): String {
        val showPassed = !com.intellij.execution.testframework.TestConsoleProperties
            .HIDE_PASSED_TESTS.value(properties)
        val showIgnored = !com.intellij.execution.testframework.TestConsoleProperties
            .HIDE_IGNORED_TEST.value(properties)
        var passed = 0
        var failed = 0
        var ignored = 0
        fun walk(current: SMTestProxy) {
            for (child in current.children) {
                if (!child.isLeaf) {
                    walk(child)
                } else when {
                    child.isIgnored -> ignored++
                    child.isDefect -> failed++
                    finishedCases.contains(child) -> passed++
                }
            }
        }
        walk(node)
        val parts = ArrayList<String>()
        if (showPassed && passed > 0) parts.add("$passed passed")
        if (failed > 0) parts.add("$failed failed")
        if (showIgnored && ignored > 0) parts.add("$ignored ignored")
        return if (parts.isEmpty()) "" else "(${parts.joinToString(", ")})"
    }

    /** The name of a group node: its label and the counters, when there are some. */
    private fun groupName(label: String, node: SMTestProxy): String {
        val suffix = countSuffix(node)
        return if (suffix.isEmpty()) label else "$label $suffix"
    }

    /** Writes the counters of every group node, on the EDT. */
    private fun applyGroupCounts() {
        installHiddenIgnoredRenderer()
        for ((proxy, label) in groupLabels) {
            proxy.setPresentableName(groupName(label, proxy))
        }
    }

    /**
     * Recounts the groups on the view mode flip (hide passed / hide ignored)
     * and repaints the tree: a group that holds ignored cases must lose the
     * "has ignored" mark once those cases are hidden (see
     * [LuaUnitHiddenIgnoredRenderer]). The icon is picked at paint time, so
     * the rows are repainted even when their texts did not change.
     */
    private fun updateGroupCounts() {
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            applyGroupCounts()
            testTrees.forEach { it.repaint() }
        }
    }

    /**
     * Puts the icon-correcting wrapper onto every tests tree. The view may
     * replace its renderer when the model is attached, so this runs again on
     * every recount — a second wrap is a no-op.
     */
    private fun installHiddenIgnoredRenderer() {
        for (tree in testTrees) {
            val current = tree.cellRenderer ?: continue
            if (current !is LuaUnitHiddenIgnoredRenderer) {
                tree.cellRenderer = LuaUnitHiddenIgnoredRenderer(
                    current,
                    properties,
                    { proxy -> caseTexts[proxy] }
                )
                tree.repaint()
            }
        }
    }

    /**
     * Recounts the groups above [node] (its suite table, its file and its
     * section): a new failed or ignored case changes their counters, and the
     * run itself shows its progress through them.
     */
    private fun refreshCountsUp(node: SMTestProxy?) {
        val chain = ArrayList<SMTestProxy>()
        var current = node
        while (current != null) {
            if (groupLabels.containsKey(current)) {
                chain.add(current)
            }
            current = current.parent
        }
        if (chain.isEmpty()) {
            return
        }
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            for (proxy in chain) {
                val label = groupLabels[proxy] ?: continue
                proxy.setPresentableName(groupName(label, proxy))
            }
        }
    }

    fun createView(): SMTRunnerConsoleView {
        // The SM overload: it returns the SM view itself (the TestConsoleProperties
        // overload wraps it into a Base view), and the SM view is the one whose
        // tree double-click goes through the test locator.
        consoleView = SMTestRunnerConnectionUtil.createConsole(properties)
        // The editor selects a case of the latest run (see [selectCase]): the
        // project keeps this console while the run's tab lives.
        CONSOLES[configuration.project] = java.lang.ref.WeakReference(this)
        // The `file:line` references of a case's output become clickable here:
        // the SM view prints a node's output through the console, and the
        // filter turns them into hyperlinks on their way.
        consoleView.addMessageFilter(LuaUnitConsoleFilter(configuration.project))
        // The platform reports the root proxy on start; the tree is built then.
        val bus = configuration.project.messageBus.connect(consoleView)
        bus.subscribe(SMTRunnerEventsListener.TEST_STATUS, object : SMTRunnerEventsAdapter() {
            override fun onTestingStarted(rootTestProxy: SMTestProxy.SMRootTestProxy) {
                buildTree(rootTestProxy)
            }

            override fun onTestingFinished(rootTestProxy: SMTestProxy.SMRootTestProxy) {
                // The form redraws the status line here (its own subscriber
                // runs first, ours is registered later): writing right after it
                // keeps our wording the last word on the line. The summary of
                // the last suite alone is written from onSuiteFinished.
                showStatusLine()
            }
        })
        // The "(N)" of the groups follows the view mode: the counters are
        // rewritten when the user flips "hide passed" or "hide ignored".
        properties.addListener(
            com.intellij.execution.testframework.TestConsoleProperties.HIDE_PASSED_TESTS
        ) { updateGroupCounts() }
        properties.addListener(
            com.intellij.execution.testframework.TestConsoleProperties.HIDE_IGNORED_TEST
        ) { updateGroupCounts() }
        // Cmd+C in the tests tree copies the node's shown name — the Java
        // way. The view may hold MORE THAN ONE tests tree (a debug tab keeps
        // its own), and the handler must sit on each of them: installed on
        // the first one only, the click in the other served a drag location
        // or nothing at all. The proxy of a path comes from the tree's own
        // API — a tree node is NOT the proxy itself.
        findTestTrees(consoleView.component, testTrees)
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
            .info("copy handler installed on ${testTrees.size} test tree(s)")
        // The "Copy Test Name" action as a component binding. The registered
        // action must keep its shortcut set for KeymapManager alone — changing
        // it fires the "ShortcutSet of global AnActions" warning. A separate,
        // never-registered instance of the same class is not global, so its
        // shortcut set is the per-component binding this code needs.
        val copyAction = LuaUnitCopyTestNameAction()
        // The keys are the active keymap's own for $Copy (Cmd+C on macOS,
        // Ctrl+C elsewhere): a user's remapping of Copy is honoured, and the
        // tree stays the one place where the binding wins over the global
        // action. A keymap with no Copy shortcut at all falls back to the
        // platform's native key, so the tree keeps its key either way.
        val copyShortcuts = com.intellij.openapi.keymap.KeymapUtil.getActiveKeymapShortcuts(
            com.intellij.openapi.actionSystem.IdeActions.ACTION_COPY
        )
        val copyKeys = if (copyShortcuts.shortcuts.isNotEmpty()) copyShortcuts else
            com.intellij.openapi.actionSystem.CustomShortcutSet(
                com.intellij.openapi.actionSystem.KeyboardShortcut(
                    javax.swing.KeyStroke.getKeyStroke(
                        java.awt.event.KeyEvent.VK_C,
                        java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
                    ),
                    null
                )
            )
        val showStateAction = LuaUnitShowStateAction()
        val selectKey = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F4, 0)
        for (tree in testTrees) {
            CONSOLES_BY_TREE[tree] = java.lang.ref.WeakReference(this)
            installSnapshotClick(tree)
            installClickNavigation(tree)
            // The key is bound to the tree as well: the platform's own
            // "Jump to Source" owns F4 globally, and only a component-level
            // binding wins over it while the tree has the focus. The action
            // itself carries the key in plugin.xml, so the menu prints it.
            showStateAction.registerCustomShortcutSet(
                com.intellij.openapi.actionSystem.CustomShortcutSet(selectKey),
                tree
            )
            tree.transferHandler = object : javax.swing.TransferHandler() {
                override fun createTransferable(component: javax.swing.JComponent): java.awt.datatransfer.Transferable? {
                    val paths = tree.selectionPaths ?: return null
                    val names = paths.mapNotNull { path -> tree.getSelectedTest(path)?.let(::copyableName) }
                        .filter { it.isNotEmpty() }
                    com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                        .info("copy: paths=${paths.size} names=${names.size} text='${names.joinToString("\\n").takeLast(120)}'")
                    if (names.isEmpty()) {
                        return null
                    }
                    return java.awt.datatransfer.StringSelection(names.joinToString("\n"))
                }

                override fun getSourceActions(component: javax.swing.JComponent): Int = COPY
            }
            // The copy action gets the active keymap's Copy shortcut
            // RIGHT ON THE TREE: a shortcut registered on the component
            // wins over the global $Copy while the tree has the focus. The
            // menu item stays the registered action, so it no longer prints
            // the key next to itself — the binding is local by design.
            copyAction.registerCustomShortcutSet(copyKeys, tree)
        }
        return consoleView
    }

    /** The run index key of the case behind [proxy], if the tree shows one. */
    fun keyOfProxy(proxy: SMTestProxy): String? = caseKeys[proxy]

    /** True when this console is shown in the selected tab of the Run tool window. */
    fun isInSelectedTab(): Boolean {
        if (!::consoleView.isInitialized) {
            return false
        }
        val toolWindow = com.intellij.openapi.wm.ToolWindowManager.getInstance(configuration.project)
            .getToolWindow(com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance().toolWindowId)
            ?: return false
        val content = toolWindow.contentManager.selectedContent ?: return false
        return javax.swing.SwingUtilities.isDescendingFrom(consoleView.component, content.component)
    }

    /** The case the tree of this console has selected, if any. */
    fun selectedProxy(): SMTestProxy? {
        if (!::consoleView.isInitialized) {
            return null
        }
        val trees = ArrayList<com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView>()
        findTestTrees(consoleView.component, trees)
        for (tree in trees) {
            (tree.selectedTest as? SMTestProxy)?.let { return it }
        }
        return null
    }

    /** Opens the captured state of the case behind [proxy]. */
    fun showState(proxy: SMTestProxy) {
        caseKeys[proxy]?.let { LuaUnitSnapshots.getInstance(configuration.project).show(it) }
    }

    /**
     * Selects the node of the case behind [key] in this run's tree. The
     * selection is the platform's own — the node gets the selection colour and
     * the tree scrolls to it, exactly as after a click on it — and the
     * listeners fire, so the "Open Source" actions see the same case the
     * reader does.
     */
    private fun selectCaseInTree(key: String) {
        if (!::consoleView.isInitialized) {
            return
        }
        val node = caseNodes[key] ?: return
        val project = configuration.project
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !::consoleView.isInitialized) {
                return@invokeLater
            }
            consoleView.resultsViewer?.selectAndNotify(node)
        }
    }

    /**
     * What a copy of a tree node puts on the clipboard: a case copies its
     * copyable name (the declared one, or the data row's — never the
     * description the tree shows in parentheses); a suite (file) node copies
     * the file's path from the project root, as a failure message names it
     * and with no line suffix; a group's name carries the live
     * "(N passed, ...)" counter — it is dropped.
     */
    private fun copyableName(proxy: SMTestProxy): String {
        LuaUnitCopyTestNameAction.savedName(proxy)?.let { return it }
        suiteNodePaths[proxy]?.let { return it }
        val shown = proxy.presentableName
        return if (proxy.isLeaf) shown else shown.replace(Regex("""\s+\([^)]*\)$"""), "")
    }

    /**
     * Double click on a case opens the state captured for it at the moment of
     * the failure. The platform opens the case's source on the same event;
     * this listener only adds the state and never consumes the event.
     *
     * <p>A case with no snapshot (a green one, or a failure outside the body,
     * where the runner's error handler never ran) simply has nothing to show.
     */
    private fun installSnapshotClick(
        tree: com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
    ) {
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (event.button != java.awt.event.MouseEvent.BUTTON1 || event.clickCount != 2) {
                    return
                }
                val path = tree.getPathForLocation(event.x, event.y)
                    ?: tree.getClosestPathForLocation(event.x, event.y) ?: return
                val proxy = com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView.getTestProxyFor(path.lastPathComponent)
                    ?: return
                val key = caseKeys[proxy]
                com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
                    "snapshot click: proxy=${proxy.javaClass.simpleName} known=${key != null} " +
                        "states=${caseKeys.size}"
                )
                if (key == null) {
                    return
                }
                LuaUnitSnapshots.getInstance(configuration.project).show(key)
            }
        })
    }

    /**
     * A single click (or an arrow key) on a case opens its declaration — the
     * line the case is declared on, the place the platform's double click used
     * to land. A double click goes on to the captured state.
     *
     * <p>The navigation listens to the mouse and the keyboard, not to the
     * selection: the selection is also moved by the editor (a caret on a
     * failure line selects its case), and a listener on it would chase its own
     * tail — one click, then another case selected by the caret, then the
     * declaration of that case.
     */
    private fun installClickNavigation(
        tree: com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
    ) {
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(event: java.awt.event.MouseEvent) {
                if (event.button != java.awt.event.MouseEvent.BUTTON1) {
                    return
                }
                val path = tree.getPathForLocation(event.x, event.y)
                    ?: tree.getClosestPathForLocation(event.x, event.y) ?: return
                // The proxy of the clicked path, not of the current selection:
                // the selection is moved after the press, and the first click
                // on another row would otherwise act on the previous case.
                val proxy = com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView.getTestProxyFor(path.lastPathComponent)
                    ?: return
                // A double click anywhere on the line opens the state: the row
                // is wider than its text, and the platform's own click handler
                // may not see the second press outside the text.
                if (event.clickCount >= 2) {
                    caseKeys[proxy]?.let {
                        LuaUnitSnapshots.getInstance(configuration.project).show(it)
                    }
                    return
                }
                caseKeys[proxy]?.let(::openAtFailure)
            }
        })
        tree.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyReleased(event: java.awt.event.KeyEvent) {
                if (event.keyCode !in NAVIGATION_KEYS) {
                    return
                }
                val proxy = tree.selectedTest ?: return
                caseKeys[proxy]?.let(::openAtFailure)
            }
        })
    }

    /**
     * Where a click on [key] opens the editor — the same place the platform's
     * double click went to before the state window took the double click:
     *
     * <ul>
     *   <li>a generated case whose message names a field of its row opens that
     *       field (`CCR_5G: CCA_INIT_2001` is the metrics line, not the row's
     *       `id`);</li>
     *   <li>every other case opens the line that threw, when it is known — a
     *       failure without a named field is not attributed to the row's
     *       header;</li>
     *   <li>a case whose failure was on its own declaration line, or that has
     *       no failure line, opens the declaration.</li>
     * </ul>
     */
    private fun openAtFailure(key: String) {
        val project = configuration.project
        // The tab outlives the project index: a run of one case (the window's
        // "Debug This Test") clears the index and republishes only its own
        // case, and the click on this tab must still find the record.
        val case = caseRecords[key] ?: LuaUnitRunIndex.getInstance(project).caseByKey(key) ?: return
        val declarationFile = case.declarationFile.ifEmpty { case.testFile }
        val declarationLine = case.declarationLine
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                return@invokeLater
            }
            var chosenFile = declarationFile
            var chosenLine = declarationLine
            val field = if (case.generated && declarationLine > 0) {
                namedFieldLine(project, declarationFile, declarationLine, case.message)
            } else {
                0
            }
            if (field > 0) {
                chosenLine = field
            } else if (case.errorFile.isNotEmpty() && case.errorLine > 0 &&
                !(case.errorFile == declarationFile && case.errorLine == declarationLine)
            ) {
                chosenFile = case.errorFile
                chosenLine = case.errorLine
            }
            open(project, chosenFile, chosenLine)
        }
    }

    /** Opens [file]:[line] without taking the focus from the tree. */
    private fun open(project: Project, file: String, line: Int) {
        if (file.isEmpty() || line <= 0) {
            return
        }
        val virtualFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(file)
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
            "select: $file:$line found=${virtualFile != null}"
        )
        if (virtualFile == null) {
            return
        }
        // The tree keeps the focus: the click only scrolls the editor to the
        // line, it does not switch the reader away from the results.
        LuaUnitNavigation.open(project, virtualFile, line, false)
    }

    /** The line of the field a generated case's message names, or 0. */
    private fun namedFieldLine(
        project: Project,
        file: String,
        line: Int,
        message: String
    ): Int = com.intellij.openapi.application.ReadAction.compute<Int, RuntimeException> {
        val virtualFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(file) ?: return@compute 0
        val psi = com.intellij.psi.PsiManager.getInstance(project).findFile(virtualFile)
            ?: return@compute 0
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            .getDocument(virtualFile) ?: return@compute 0
        LuaUnitDataRows.namedFieldLine(psi, document, line, message)
    }

    /** Every tests tree of the view, anywhere among its components. */
    private fun findTestTrees(
        component: java.awt.Component?,
        found: MutableList<com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView>
    ) {
        if (component is com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView) {
            found.add(component)
            return
        }
        if (component is java.awt.Container) {
            for (child in component.components) {
                findTestTrees(child, found)
            }
        }
    }

    /**
     * The "Rerun Failed Tests" action for the run's tab. The platform puts the
     * actions of an ExecutionResult into the tab's toolbar — this is the way
     * a JVM runner's rerun-failed button gets there.
     */
    fun rerunFailedAction(): com.intellij.openapi.actionSystem.AnAction =
        LuaUnitRerunFailedTestsAction(consoleView, this).also {
            it.init(properties)
            // Without a model the button never enables: the results viewer is
            // the model of the finished tree (it knows the failed leaves).
            it.setModelProvider { consoleView.resultsViewer }
        }

    /**
     * The run was stopped: the suite processes are destroyed, no case result
     * will ever arrive, and the tree would keep its nodes spinning and the
     * root at "Running tests..." forever (the Stop button is already grey
     * by then). Close everything that is still open.
     */
    fun onStopped() {
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            if (root == null) {
                return@invokeLater
            }
            // The run was stopped: the marks stay hidden no longer. The index
            // was not touched, so the previous run's results come back.
            LuaUnitHighlights.finish(configuration.project)
            // A case that has not reported its end never will: mark it not
            // run, the way the end of the whole run does.
            for (proxy in caseProxies.values) {
                if (!proxy.isDefect && !proxy.isIgnored && !finishedCases.contains(proxy)) {
                    proxy.setTestIgnored("not run", "")
                }
            }
            // Close the files and the sections: an open group node is
            // painted as failed by the platform. setFinished on an already
            // finished node is what the normal end of a suite does too.
            for (node in groupLabels.keys) {
                node.setFinished()
            }
            root?.setFinished()
            writeStatusLine(final = true)
        }
    }

    /** The summary wording and the color on the status line, on the EDT. */
    // The platform's only public check, Disposer.isDisposed, is deprecated
    // without a public replacement (ObjectTree.isDisposed is package-private).
    @Suppress("DEPRECATION")
    private fun showStatusLine() {
        // One write right away: the platform's final repaints of the line
        // happen around the process termination, and a long double-deferred
        // write left the line dark for a visible moment in between.
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            writeStatusLine(final = true)
        }
        // Two short-delay rewrites follow: whatever late repaint the platform
        // schedules (the tab's "Terminated" pass among them), our wording is
        // back within a blink, not after a dark second.
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            // The tab may be closed before the rewrite runs: an Alarm on a
            // disposed console is an error the platform logs as SEVERE.
            if (com.intellij.openapi.util.Disposer.isDisposed(consoleView)) {
                return@invokeLater
            }
            com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, consoleView)
                .addRequest({ writeStatusLine(final = true) }, 150)
            com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, consoleView)
                .addRequest({ writeStatusLine(final = true) }, 600)
        }
    }

    /** The live counters on the line while the run goes on. */
    private fun updateStatusLineLive() {
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            writeStatusLine(final = false)
        }
    }

    /** The one place that writes the wording, the colors and the icon. */
    private fun writeStatusLine(final: Boolean) {
        if (!::consoleView.isInitialized) {
            return
        }
        var passed = 0
        var failed = 0
        var ignoredCount = 0
        var running = 0
        var millis = 0L
        for (proxy in caseProxies.values) {
            when {
                proxy.isIgnored -> ignoredCount++
                proxy.isDefect -> failed++
                finishedCases.contains(proxy) -> passed++
                else -> running++
            }
            proxy.duration?.let { millis += it }
        }
        val line = consoleView.resultsViewer?.statusLine
        if (line == null) {
            return
        }
        val summary = summaryLine(passed, failed, ignoredCount, millis)
        if (!final) {
            // While the run goes on there is no verdict yet: no icon, no
            // status — only the live counters, the way a JUnit line ticks.
            writeStatusPieces(line, passed, failed, ignoredCount, running, null, null)
            return
        }
        writeStatusPieces(
            line, passed, failed, ignoredCount, running,
            if (failed > 0) "failed" else "passed",
            if (failed > 0) {
                com.intellij.icons.AllIcons.RunConfigurations.TestState.Red2
            } else {
                com.intellij.icons.AllIcons.RunConfigurations.TestState.Green2
            }
        )
    }

    /** The colored pieces of the line, the way the platform paints its own. */
    private fun writeStatusPieces(
        line: com.intellij.execution.testframework.ui.TestStatusLine,
        passed: Int,
        failed: Int,
        ignored: Int,
        running: Int,
        status: String?,
        icon: javax.swing.Icon?
    ) {
        val state = statusStateOf(line)
        if (state == null) {
            line.setText(summaryLine(passed, failed, ignored, 0))
            if (status != null) {
                line.setStatus(status)
                line.onTestsDone { icon }
            }
            return
        }
        val failedAttrs = com.intellij.ui.SimpleTextAttributes(
            com.intellij.ui.SimpleTextAttributes.STYLE_PLAIN,
            com.intellij.util.ui.JBUI.CurrentTheme.Label.errorForeground()
        )
        val runningAttrs = com.intellij.ui.SimpleTextAttributes(
            com.intellij.ui.SimpleTextAttributes.STYLE_PLAIN,
            com.intellij.util.ui.JBUI.CurrentTheme.Label.warningForeground()
        )
        val passedAttrs = com.intellij.ui.SimpleTextAttributes(
            com.intellij.ui.SimpleTextAttributes.STYLE_PLAIN,
            // There is no success color in the theme labels; this green reads
            // well on both the light and the dark one.
            com.intellij.ui.JBColor(java.awt.Color(0x1E, 0x8C, 0x3C), java.awt.Color(0x49, 0x9C, 0x54))
        )
        val grayed = com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES
        state.clear()
        icon?.let { state.setIcon(it) }
        var wrote = false
        if (failed > 0) {
            state.append("${plural(failed, "test")} failed", failedAttrs)
            wrote = true
        }
        if (passed > 0) {
            if (wrote) state.append(", ", com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
            state.append("$passed passed", passedAttrs)
            wrote = true
        }
        if (ignored > 0) {
            if (wrote) state.append(", ", com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
            // The ignored cases did not run — a secondary fact, gray like the
            // totals, not a warning color.
            state.append("$ignored ignored", grayed)
            wrote = true
        }
        if (!wrote) {
            state.append("no tests", com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES)
        }
        if (status != null) {
            state.append(
                "  ${plural(passed + failed + ignored, "test")} total",
                grayed
            )
            line.setStatus(status)
        }
    }

    /**
     * The component the wording of the line is painted on. It is protected in
     * the platform class — the only colored write into the line is through
     * it, so the field is taken reflectively and cached; on any failure the
     * plain setText is the fallback.
     */
    @Volatile
    private var cachedStatusState: com.intellij.ui.SimpleColoredComponent? = null

    @Volatile
    private var statusStateLookupDone = false

    private fun statusStateOf(line: com.intellij.execution.testframework.ui.TestStatusLine):
            com.intellij.ui.SimpleColoredComponent? {
        if (statusStateLookupDone) {
            return cachedStatusState
        }
        val state = try {
            val field = line.javaClass.getDeclaredField("myState")
            field.isAccessible = true
            field.get(line) as? com.intellij.ui.SimpleColoredComponent
        } catch (e: Exception) {
            null
        }
        cachedStatusState = state
        statusStateLookupDone = true
        return state
    }

    /**
     * Starts every suite and returns their processes. The suites run in
     * parallel: they are independent Lua processes (one per test file).
     *
     * <p>Under Debug the suites run one at a time — there is a single mobdebug
     * port — and each Lua process is created only when its turn comes:
     * `OSProcessHandler` starts the process in its constructor, so creating
     * them all up front would run the whole suite in parallel anyway (a crowd
     * of lua processes, none of them debugged yet). The stop button breaks the
     * chain: a destroyed process must not start the next one.
     */
    fun start(
        suites: List<LuaUnitSuite>,
        processGroup: LuaUnitProcessGroupHandler? = null
    ): List<ProcessHandler> {
        // The tab of this run is the one a restart restores: the index keeps
        // the configuration it belongs to.
        LuaUnitRunIndex.getInstance(configuration.project).noteConfiguration(configuration.name)
        // The run begins: the marks of the previous one must not be read as
        // this run's results while it goes.
        progressPublished = false
        publishAlarm.cancelAllRequests()
        LuaUnitHighlights.start(configuration.project)
        if (debugPort != null) {
            val handlers = ArrayList<ProcessHandler>(suites.size)
            fun startNext(index: Int) {
                if (index >= suites.size) {
                    return
                }
                val suite = suites[index]
                com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                    .info("debug chain: starting suite ${suite.key} (${index + 1}/${suites.size})")
                val handler = LuaUnitSuiteProcessHandler(
                    suite, this,
                    LuaUnitRunnerScript.commandLine(
                        configuration, suite.key, suite.pattern,
                        debugPort = debugPort, caseNames = suite.caseNames
                    )
                )
                processGroup?.track(handler)
                handler.addProcessListener(object : com.intellij.execution.process.ProcessListener {
                    override fun processTerminated(event: com.intellij.execution.process.ProcessEvent) {
                        // The platform fires processWillTerminate(true) for a
                        // process that ends on its own just as well, so "was it
                        // stopped?" cannot be read from that flag — the
                        // group's own stopping state is the only reliable
                        // "the user pressed stop" signal.
                        if (processGroup?.isStopping != true) {
                            startNext(index + 1)
                        }
                    }
                })
                handlers.add(handler)
                handler.startNotify()
            }
            startNext(0)
            return handlers
        }
        val handlers = suites.map { suite ->
            LuaUnitSuiteProcessHandler(suite, this, LuaUnitRunnerScript.commandLine(
                configuration,
                suite.key,
                suite.pattern,
                debugPort = debugPort,
                caseNames = suite.caseNames
            ))
        }
        // The stop button goes through the group (it destroys every tracked
        // process); an own "kill the others" listener here is not only
        // redundant — it misfires: the platform fires processWillTerminate(true)
        // for a process that ends on its own as well, so a first suite that
        // finishes normally used to kill every still-running one.
        handlers.forEach { it.startNotify() }
        return handlers
    }

    // ---------------------------------------------------------------- tree

    private fun buildTree(rootProxy: SMTestProxy.SMRootTestProxy): Unit = synchronized(lock) {
        if (root != null) {
            return
        }
        root = rootProxy
        rootProxy.setTreeBuildBeforeStart()
        // The SM runner names the root by its state ("Running tests", then
        // "Terminated"); a fixed name keeps the header calm while the run goes.
        rootProxy.setPresentableName("Lua tests")
        // The nodes are built from `suites`, not from the discovered tree: a
        // one-case run filters its cases there, and the tree must show exactly
        // what runs.
        class Group(val title: String?, val suites: MutableList<LuaUnitSuite> = ArrayList())
        val groups = LinkedHashMap<String?, Group>()
        for (suite in suites) {
            groups.getOrPut(suite.section) { Group(suite.section) }.suites.add(suite)
        }
        for (group in groups.values) {
            // The suites are filled with their cases BEFORE they are added to
            // the section (and the section — to the root): SMTestProxy caches
            // "is this suite empty" on the first question, and a node asked
            // while it still has no children stays "empty" forever — a dot
            // icon on a fully green group.
            val sectionChildren = ArrayList<SMTestProxy>()
            for (suite in group.suites) {
                // No location URL on a file node that has cases: a double-click
                // on it toggles the node, the way the user expects it to. A
                // file without a single case (a plain script the runner
                // executes on load) has nothing to toggle: the click opens the
                // file at its first line instead.
                val suiteUrl = if (suite.cases.isEmpty()) {
                    "file:///" + absolutePathOf(suite.file).trimStart('/') + ":1"
                } else {
                    null
                }
                val suiteNode = SMTestProxy(suite.displayName, true, suiteUrl)
                suiteNode.setLocator(LuaUnitTestLocator())
                // The node shows the file's own name with its counter: the
                // section already says which directory it lives in.
                groupLabels[suiteNode] = suite.file.fileName.toString()
                // Cmd+C on the node copies the file's path from the project
                // root (the display name already is one), never a drag URL
                // with a ":1" line suffix.
                suiteNodePaths[suiteNode] = suite.displayName
                // A file node WITH cases has no location URL (a double-click
                // toggles it), so the platform builds no Run entries for it:
                // these actions run the whole file instead. A file without a
                // case keeps its URL and the platform's own entries, which
                // already start exactly that file.
                if (suite.cases.isNotEmpty()) {
                    LuaUnitSuiteNodeFiles.remember(suiteNode, suite.file)
                }
                suiteById(suite.displayName)?.proxy = suiteNode
                // The suite tables of the whole FILE decide whether the cases
                // are grouped: a run of one table of a two-table file still
                // shows that table as a group. Only a file with a single table
                // keeps its cases directly on the file node. The groups follow
                // the file: the line of a table's first test, the way a reader
                // meets them (a table declared above, but with its tests
                // below another one's, comes second — the tests are what the
                // reader looks for).
                val discovered = discoveredCases(suite)
                val owners = LinkedHashSet<String>()
                val firstTestLine = HashMap<String, Int>()
                for (case in discovered) {
                    val owner = ownerOf(case)
                    if (owner.isEmpty()) {
                        continue
                    }
                    owners.add(owner)
                    val line = case.source?.line ?: continue
                    val known = firstTestLine[owner]
                    if (known == null || line < known) {
                        firstTestLine[owner] = line
                    }
                }
                val grouped = owners.size > 1
                val byOwner = LinkedHashMap<String, MutableList<LuaUnitNode.Case>>()
                for (case in suite.cases) {
                    byOwner.getOrPut(ownerOf(case)) { ArrayList() }.add(case)
                }
                // A plain global test belongs to no table: it stays on the file.
                for (case in byOwner[""].orEmpty()) {
                    suiteNode.addChild(caseProxyOf(suite, case))
                }
                val ordered = owners.filter { byOwner.containsKey(it) }.sortedWith(
                    compareBy({ firstTestLine[it] ?: Int.MAX_VALUE }, { it })
                )
                com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                    .info("tree groups ${suite.displayName}: owners=$owners lines=$firstTestLine cases=${byOwner.keys}")
                for (owner in ordered) {
                    val ownerCases = byOwner[owner] ?: continue
                    val ownerNode: SMTestProxy? = if (grouped) {
                        SMTestProxy(owner, true, null).also {
                            it.setLocator(LuaUnitTestLocator())
                            groupLabels[it] = owner
                            classProxies.add(it)
                            // Started right away, like a section: the group
                            // reports progress instead of a red cross of
                            // "never finished" while the run goes.
                            it.setSuiteStarted()
                        }
                    } else {
                        null
                    }
                    // The children go in before their group is added to the
                    // file: SMTestProxy caches "is this suite empty" on the
                    // first question (see the section loop below).
                    for (case in ownerCases) {
                        (ownerNode ?: suiteNode).addChild(caseProxyOf(suite, case))
                    }
                    if (ownerNode != null) {
                        suiteNode.addChild(ownerNode)
                    }
                }
                sectionChildren.add(suiteNode)
            }
            val sectionProxy = if (group.title.isNullOrEmpty()) rootProxy else {
                SMTestProxy(group.title, true, null).also {
                    groupLabels[it] = group.title
                    sectionChildren.forEach { child -> it.addChild(child) }
                    rootProxy.addChild(it)
                    sectionProxies.add(it)
                    // Start it right away so the group reports progress, not a
                    // red cross of "never finished".
                    it.setSuiteStarted()
                }
            }
            if (sectionProxy === rootProxy) {
                sectionChildren.forEach { rootProxy.addChild(it) }
            }
        }
        // Replay the events that arrived before the tree was built, in the
        // order they arrived: a case's output goes under its "PASSED" line
        // only then. (The states, the suite finishes and the output used to
        // sit in three buffers replayed states-first, which put the marker
        // above the output of the very first cases of a run.)
        val replay = ArrayList(journal)
        journal.clear()
        for (event in replay) {
            event()
        }
        // The names of the groups (with their counters) are set once every
        // child is in place; deferred to the EDT like every other tree edit.
        updateGroupCounts()
    }

    /**
     * Fills the already built tree with the results of the last run, without
     * any process: the tab a restart brings back. A stored case is matched to
     * its node by the file it ran from and the name the console reported; a
     * case whose node is not in this tree (the file is gone from the manifest,
     * the scope changed) is skipped.
     *
     * <p>The stack and the two compared values are stored with the record (see
     * [LuaUnitRunIndex.CaseResult]), so the restored tree opens the same diff
     * and the same frames a live run had.
     */
    fun restore(cases: Collection<LuaUnitRunIndex.CaseResult>) {
        synchronized(lock) { restoreLocked(cases) }
    }

    private fun restoreLocked(cases: Collection<LuaUnitRunIndex.CaseResult>) {
        if (root == null) {
            return
        }
        for (stored in cases) {
            val file = try {
                java.io.File(stored.testFile).toPath()
            } catch (e: Exception) {
                continue
            }
            val suite = suites.firstOrNull { sameFile(file, it.file) } ?: continue
            val known = suite.cases.firstOrNull {
                it.name == stored.caseName || it.displayName == stored.caseName
            } ?: continue
            val node = caseProxies[key(suite.key, known.name)] ?: continue
            if (stored.failed) {
                val saved = runCatching {
                    LuaUnitSnapshots.getInstance(configuration.project)
                        .caseLogOf(stored.testFile, stored.caseName)
                }.getOrNull()
                if (saved != null && (saved.chunks.isNotEmpty() || saved.message.isNotEmpty())) {
                    // The log the snapshot saved: the output of the case and
                    // its failure, the same shape a live run's node gets.
                    applyCaseLog(node, saved)
                    // A comparison is "failed" even when LuaUnit reported the
                    // case as an error — the same flag the live run passes.
                    markAncestorsFailed(node, !saved.isComparison && saved.error)
                    failures.add(LuaUnitFailure(suite.displayName, stored.caseName))
                } else {
                    // No snapshot for the case (it passed its last run, or the
                    // state was not captured): the run index alone answers.
                    val trace = stackTextOf(stored)
                    val expected = stored.expected
                    val actual = stored.actual
                    if (expected != null && actual != null) {
                        val values = buildString {
                            append("expected: ").append(expected).append('\n')
                            append("actual: ").append(actual)
                            if (!trace.isNullOrEmpty()) {
                                append('\n').append(trace)
                            }
                        }
                        node.setTestComparisonFailed(
                            shortMessage(stored.message.ifEmpty { stored.failureText }),
                            values,
                            LuaUnitFixtureMatch.renderLike(stored.fixturePath, actual) ?: actual,
                            expected,
                            null,
                            stored.fixturePath,
                            false
                        )
                    } else {
                        node.setTestFailed(
                            stored.message.ifEmpty { stored.failureText },
                            trace,
                            stored.error
                        )
                    }
                    markAncestorsFailed(node, stored.error)
                    failures.add(LuaUnitFailure(suite.displayName, stored.caseName))
                }
            }
            node.setFinished()
            finishedCases.add(node)
            // The restored node answers a double-click the same way a live one
            // does: the state of its case is looked up by the run index key.
            caseNodes[stored.key()] = node
            caseKeys[node] = stored.key()
            caseRecords[stored.key()] = stored
            refreshCountsUp(node)
        }
        // The groups of a live run are closed by their suites' events; nothing
        // will close them here, and an open group is painted as failed.
        for (node in groupLabels.keys) {
            node.setFinished()
        }
        root?.setFinished()
        updateGroupCounts()
        updateStatusLineLive()
    }

    /**
     * Marks the groups above a failed [node]: the suite, the section and the
     * root take the defect of their children. The platform does not propagate
     * a child's defect upwards, and a group's icon follows its own state, so
     * every ancestor is marked here.
     *
     * <p>A group of errors is the platform's "error", not a failed assertion:
     * its icon is the red circle of the worst child, and a later failed
     * assertion must not repaint such a group as "failed".
     */
    private fun markAncestorsFailed(node: SMTestProxy, isError: Boolean) {
        var ancestor = node.parent
        while (ancestor != null) {
            val alreadyError =
                ancestor.magnitudeInfo == TestStateInfo.Magnitude.ERROR_INDEX
            if (!alreadyError && (isError || !ancestor.isDefect)) {
                ancestor.setTestFailed("Contains failed tests", null, isError)
            }
            ancestor = ancestor.parent
        }
    }

    /** The traceback of a restored failure, rebuilt from its stored frames. */
    private fun stackTextOf(case: LuaUnitRunIndex.CaseResult): String? {
        if (case.stack.isEmpty()) {
            return null
        }
        return buildString {
            append("stack traceback:")
            for (frame in case.stack) {
                append("\n\t").append(displayPath(frame.file)).append(':').append(frame.line)
                if (frame.functionName.isNotEmpty()) {
                    append(": in ").append(frame.functionName)
                }
            }
        }
    }


    /**
     * A path as the console prints it: a file inside the project is shown from
     * the project root, the way a live run's traceback reads.
     */
    private fun displayPath(file: String): String {
        val base = configuration.project.basePath?.trimEnd('/') ?: return file
        return if (file.startsWith("$base/")) file.substring(base.length + 1) else file
    }

    /** A suite's or case's file as an absolute path: relative files (the
      * manifest's entries, a discovery source) resolve from the project root,
      * the only base they are relative to. */
    private fun absolutePathOf(file: java.nio.file.Path): String {
        val text = file.toString()
        if (java.io.File(text).isAbsolute || file.isAbsolute) {
            return text
        }
        val base = configuration.project.basePath ?: return text
        return "$base/$text"
    }

    private fun suiteById(name: String): LuaUnitSuite? = suites.firstOrNull { it.key == name }

    /** The suite table a case is declared on: "ABCGroup" for
      * "ABCGroup.test_x", an empty string for a plain global test. The owner is
      * read from the case itself: a generated case's name may contain dots of
      * its own, so "the text before the last dot" is not the owner there. */
    private fun ownerOf(case: LuaUnitNode.Case): String = case.owner

    /** Every case the discovery found for [suite]'s file, not the run's subset. */
    private fun discoveredCases(suite: LuaUnitSuite): List<LuaUnitNode.Case> {
        for (section in tree.sections) {
            for (known in section.suites) {
                if (sameFile(known.file, suite.file)) {
                    return known.cases
                }
            }
        }
        return suite.cases
    }

    private fun sameFile(a: java.nio.file.Path, b: java.nio.file.Path): Boolean =
        try {
            a.toAbsolutePath().normalize() == b.toAbsolutePath().normalize()
        } catch (e: Exception) {
            a == b
        }

    /**
     * The tree node of one discovered case: named by the full LuaUnit name (the
     * SM runner matches the events by it), linked to its declaration, its copy
     * name and its ignored state.
     */
    private fun caseProxyOf(suite: LuaUnitSuite, case: LuaUnitNode.Case): SMTestProxy {
        val source = case.source
        val locationUrl = when {
            source != null -> {
                var url = "file:///" + absolutePathOf(source.file).trimStart('/') + ":${source.line}"
                // A generated case lives in a data module, but it runs in the
                // test file that builds it from the row. The node keeps the row
                // as its location (a double-click opens the declaration) and
                // names the generator and the case after it, so the tree's
                // "Run 'X'" starts that case instead of the data module as a
                // plain Lua script.
                if (case.generated && !sameFile(source.file, suite.file)) {
                    url += LuaUnitTestLocator.GENERATED_CASE_MARK +
                        absolutePathOf(suite.file) +
                        LuaUnitTestLocator.GENERATED_CASE_MARK + case.name
                }
                url
            }
            else -> null
        }
        // The proxy is named by the full test name: the short name is only
        // what the tree shows.
        val caseProxy = SMTestProxy(case.name, false, locationUrl)
        // Without a locator the proxy answers "no location" and a double-click
        // on the node opens nothing.
        caseProxy.setLocator(LuaUnitTestLocator())
        // The presentable name is the text the tree's incremental search
        // matches, so it keeps the full LuaUnit name — `test_x` included: a
        // case is found by the name it is declared with, not only by the
        // short one the tree paints. The description stays in it for the
        // same reason.
        caseProxy.setPresentableName(
            if (case.description.isBlank()) case.name
            else "${case.name} (${case.description})"
        )
        // Every case gets a painted text, not only the one with a
        // description: the proxy name is the full one, which the tree must
        // not show (see [LuaUnitHiddenIgnoredRenderer]).
        caseTexts[caseProxy] = LuaUnitHiddenIgnoredRenderer.CaseText(case.displayName, case.description)
        LuaUnitCopyTestNameAction.remember(caseProxy, case)
        if (case.ignored) {
            // A commented-out case: no run. The tree paints it as ignored by
            // its state; the name stays the case's own
            // ("CCR_HDAS-52 (HDAS-93: disabled)").
            caseProxy.setTestIgnored("", "")
        }
        caseProxies[key(suite.displayName, case.name)] = caseProxy
        return caseProxy
    }

    private fun key(suite: String, case: String) = "$suite\u0000$case"

    /** Prints the green "PASSED" marker of a case into the console. */
    private fun printPassed(node: SMTestProxy) {
        // Into the node's own output, green: that is what a click on the test shows.
        printTo(node, "PASSED\n", false)
        appendRunLog("PASSED\n")
    }

    // -------------------------------------------------------------- events

    /** Runs [block] on the built tree, or queues it for the replay in
      * [buildTree] when the tree does not exist yet. Called under [lock]. */
    private fun nowOrDefer(block: () -> Unit) {
        if (root == null) {
            journal.add(block)
        } else {
            block()
        }
    }

    fun onSuiteStarted(suite: LuaUnitSuite) = synchronized(lock) {
        nowOrDefer { onSuiteStartedNow(suite) }
    }

    private fun onSuiteStartedNow(suite: LuaUnitSuite) {
        // The debugger runs the suites one after another, and a Lua process
        // under the mobdebug hook is slow: say which one is starting and
        // where in the queue it is, so the long quiet stretches between two
        // suites are explained. The line goes to the suite's own node (shown
        // when selected) and, under Debug, to the console of the session.
        if (debugPort != null) {
            val progress = "(${finishedSuites + 1}/${suites.size})"
            onOutput(suite, null, "Suite ${suite.key}: starting $progress\n", false)
        }
        suite.proxy?.setSuiteStarted()
    }

    /** luaunit.skip("reason"): the case is ignored, not failed. */
    fun onCaseSkipped(suite: LuaUnitSuite, name: String, reason: String) = synchronized(lock) {
        nowOrDefer { onCaseSkippedNow(suite, name, reason) }
    }

    private fun onCaseSkippedNow(suite: LuaUnitSuite, name: String, reason: String) {
        val node = caseProxies[key(suite.key, name)]
        if (node != null) {
            node.setTestIgnored(reason, "")
            // The reason goes into the tree as the case's explanation: the
            // proxy name carries it for the search, the painted text shows it
            // grey after the name.
            node.setPresentableName("${node.presentableName} ($reason)")
            caseTexts[node]?.let {
                caseTexts[node] = LuaUnitHiddenIgnoredRenderer.CaseText(it.name, reason)
            }
            node.setFinished()
            refreshCountsUp(node)
        }
    }

    /**
     * The file itself failed before any case could start: it did not load (a
     * missing module, a syntax error). No case node can take such a failure,
     * and once it is dropped every case of the file stays silently "not run" —
     * the tree then reads as "everything is ignored" instead of "the file
     * failed". The file's own node turns red with the message, which also goes
     * to the console.
     */
    fun onSuiteFailure(suite: LuaUnitSuite, failure: LuaUnitProtocol.Failure) = synchronized(lock) {
        nowOrDefer { onSuiteFailureNow(suite, normalizeFailure(failure)) }
    }

    private fun onSuiteFailureNow(suite: LuaUnitSuite, failure: LuaUnitProtocol.Failure) {
        // The failure belongs to the file: no case was open when it happened
        // (a missing module, a syntax error, a plain script that threw while
        // loading). The tree shows it on the file's node; the editor marks it
        // on the first line of the file — see [LuaUnitFailureInlayHints].
        rememberFileFailure(suite, failure)
        val node = suite.proxy ?: return
        // The message and the trace are the node's own state: a double-click
        // still goes to the file, not to the failing line of the runner, and
        // the console prints the state once. Printing them by hand as well put
        // a plain script's load failure into the output twice — once when the
        // event arrived and once more on the replay after the process exit.
        node.setTestFailed(failure.message, failure.trace, failure.isError)
        refreshCountsUp(node)
    }

    /**
     * The state of a case at the moment it failed, as the runner serialized
     * it. The state is parsed here, on the suite's reader thread, and kept by
     * the project: the case node and its debug window may outlive this console.
     */
    fun onSnapshot(suite: LuaUnitSuite, name: String, json: String) {
        val snapshot = LuaUnitSnapshot.parse(
            json,
            configuration.workingDirOrDefault() ?: configuration.project.basePath
        )
        if (snapshot == null) {
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                .info("snapshot of $name is not readable (${json.length} chars)")
            return
        }
        val testFile = LuaUnitRunIndex.canonical(absolutePathOf(suite.file))
        // What the innermost frame is called when the runner cannot name it:
        // a generated case is known by its data row, a declared one by its
        // method name.
        val known = suite.cases.firstOrNull { it.name == name || it.displayName == name }
        val fallback = if (known?.generated == true) known.displayName else name.substringAfterLast('.')
        LuaUnitSnapshots.getInstance(configuration.project).put(
            testFile,
            name,
            fallback,
            configuration.workingDirOrDefault() ?: configuration.project.basePath,
            json
        )
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
            "snapshot of $name: frames=${snapshot.frames.size} globals=${snapshot.globals.size} " +
                "truncated=${snapshot.truncated} first=${snapshot.frames.firstOrNull()?.file}"
        )
    }

    fun onCaseStarted(suite: LuaUnitSuite, name: String) {
        // Captured at the event, not at the replay: a deferred start must not
        // zero the case's duration.
        val started = System.currentTimeMillis()
        synchronized(lock) {
            nowOrDefer { onCaseStartedAt(suite, name, started) }
        }
    }

    private fun onCaseStartedAt(suite: LuaUnitSuite, name: String, started: Long) {
        caseStarts[key(suite.key, name)] = started
        val node = caseProxies[key(suite.key, name)] ?: return
        node.setStarted()
    }

    fun onCaseFinished(
        suite: LuaUnitSuite,
        name: String,
        failure: LuaUnitProtocol.Failure?,
        fixtures: List<String> = emptyList()
    ) = synchronized(lock) {
        nowOrDefer { onCaseFinishedNow(suite, name, failure?.let { normalizeFailure(it) }, fixtures) }
    }

    private fun onCaseFinishedNow(
        suite: LuaUnitSuite,
        name: String,
        failure: LuaUnitProtocol.Failure?,
        fixtures: List<String>
    ) {
        val node = caseProxies[key(suite.key, name)]
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
            .info("onCaseFinished name=$name node=${node != null} failure=${failure != null}")
        if (node == null) {
            // The case is not of this run's tree (it was filtered, say): no
            // node will ever take it.
            return
        }
        applyCaseFinished(node, suite, name, failure, fixtures)
        scheduleProgressPublish()
    }

    /**
     * Asks for the finished cases to be published a second from now: the
     * editor shows a long run's failures while it still goes. The request is
     * coalesced — a suite that finishes a case every millisecond is published
     * once a second, not a thousand times.
     */
    private fun scheduleProgressPublish() {
        publishAlarm.cancelAllRequests()
        publishAlarm.addRequest({ publishProgress() }, 1000)
    }

    /** Publishes what the run has finished so far and repaints the marks. */
    private fun publishProgress() {
        val results = synchronized(lock) { ArrayList(runResults.values) }
        if (results.isEmpty()) {
            return
        }
        val project = configuration.project
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !LuaUnitHighlights.isRunning()) {
                return@invokeLater
            }
            val newRun = !progressPublished
            progressPublished = true
            LuaUnitRunIndex.getInstance(project).publish(results, newRun)
            LuaUnitHighlights.refreshMarks(project, "run progress")
        }
    }

    /**
     * Saves the log of a failure with its case's snapshot: the state window
     * and the restored tab read it back later. A failure here must not break
     * the node: the run's tree is more important than the snapshot's log.
     */
    private fun saveCaseLog(name: String, log: LuaUnitSnapshots.CaseLog) {
        runCatching {
            LuaUnitSnapshots.getInstance(configuration.project)
                .saveCaseLog(name, log.message, log.expected, log.actual, log.trace, log.error, log.fixturePath)
        }.onFailure {
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                .warn("state failure not saved: ${it.message}", it)
        }
    }

    /**
     * Puts a case log onto its node: the raw output first, then the failure —
     * the very shape a live run's node gets and a restored tab replays.
     */
    fun applyCaseLog(node: SMTestProxy, log: LuaUnitSnapshots.CaseLog) {
        for (chunk in log.chunks) {
            printTo(node, chunk.first, chunk.second)
        }
        if (log.isComparison) {
            val expected = log.expected ?: return
            val actual = log.actual ?: return
            // The platform's comparison panel with its "<Click to see
            // difference>" link: (message, stackTrace, actual, expected).
            // The fixture the expected value was read from is handed to the
            // platform as the expected file: its own panel then opens that
            // file as the Expected side, the same way the inlay hint does.
            node.setTestComparisonFailed(
                log.message,
                log.valuesText().orEmpty(),
                LuaUnitFixtureMatch.renderLike(log.fixturePath, actual) ?: actual,
                expected,
                null,
                log.fixturePath,
                false
            )
        } else if (log.message.isNotEmpty() || !log.trace.isNullOrEmpty()) {
            node.setTestFailed(log.message, log.trace, log.error)
        }
    }

    /** Puts a finished case onto its node: the red/green state and the output. */
    private fun applyCaseFinished(
        node: SMTestProxy,
        suite: LuaUnitSuite,
        name: String,
        failure: LuaUnitProtocol.Failure?,
        fixtures: List<String>
    ) {
        // The case's own fixtures, in canonical form, and the one the
        // expected value was read from (if any). Found once: the comparison
        // panel and the run index use the same answer.
        val caseFixtures = fixtures.mapNotNull { resolveFixture(it) }.distinct().toMutableList()
        val fixturePath = fixturePathOf(failure, caseFixtures)
        if (failure != null) {
            val trace = failure.trace
            val comparison = failure.expected != null && failure.actual != null
            // The trace the state of the node carries: a comparison keeps only
            // the frames of the traceback (the values go to the diff), any
            // other failure is taken as it came.
            val stateTrace = if (comparison) {
                trace?.let { text ->
                    val at = text.indexOf("stack traceback:")
                    if (at >= 0) text.substring(at) else null
                }
            } else {
                trace
            }
            val stateMessage = if (comparison) shortMessage(failure.message) else failure.message
            val log = LuaUnitSnapshots.CaseLog().apply {
                this.message = stateMessage
                expected = failure.expected
                actual = failure.actual
                this.trace = stateTrace
                error = failure.isError
                this.fixturePath = fixturePath
            }
            // One log for every view: the saved state of the snapshot's tab
            // and the node of the run's tree render the same fields.
            saveCaseLog(name, log)
            applyCaseLog(node, log)
            // A group (the suite, the section, the root) does not turn red by
            // itself: SMTestProxy does not propagate a child's defect upwards,
            // and a group's icon follows its own state. Mark every ancestor,
            // the way the platform runners' trees do. The state repeats the
            // node's own: a comparison is "failed" even when LuaUnit reported
            // its status as an error.
            markAncestorsFailed(node, !comparison && failure.isError)
            failures.add(LuaUnitFailure(suite.displayName, failure.name))
        } else {
            // A green case prints neither its "PASSED" line nor its fixtures
            // any more (the fixtures of a failure are dropped the same way —
            // see the branch above): the console keeps the failures only, the
            // results are in the tree. Uncomment the lines to bring the output
            // back.
            // printPassed(node)
            // val fixturesText = SuiteOutputKeys.fixturesBlock(fixtures)
            // if (fixturesText.isNotEmpty()) {
            //     printTo(node, fixturesText, false)
            // }
        }
        node.setFinished()
        finishedCases.add(node)
        // The suite's and the section's counters move with every finished case.
        refreshCountsUp(node)
        // The status line ticks with the run too, the way a JUnit line does.
        updateStatusLineLive()
        // The SM proxy does not derive a case's duration from its start and
        // end times: without an explicit value the summary would always read
        // "0 ms", so the wall time between the CASE marker and the result is
        // what the node (and, summed by the parents, the whole tree) shows.
        caseStarts.remove(key(suite.key, name))?.let { started ->
            node.setDuration(System.currentTimeMillis() - started)
        }
        // The editor integrations (code vision, the fixture panel, the project
        // view) read this map after the run; it is filled per case so a partial
        // run keeps the records of the cases it did not touch.
        val record = rememberCaseResult(suite, name, failure, caseFixtures, fixturePath)
        // A case that passed has no state at failure any more: the record of a
        // previous run must not answer the click on this green node.
        if (!record.failed) {
            LuaUnitSnapshots.getInstance(configuration.project).remove(record.testFile, name)
        }
        // The very node the tree shows for this case: the editor selects it
        // when the reader chooses the case by the caret.
        caseNodes[record.key()] = node
        caseKeys[node] = record.key()
        caseRecords[record.key()] = record
        // The caret may have chosen this case before the run reported it (the
        // reader opened the failure line while the suite was still going): the
        // node appears already selected.
        if (LuaUnitRunIndex.getInstance(configuration.project).activeCaseKey() == record.key()) {
            selectCase(configuration.project, record.key())
        }
    }

    /**
     * The fixture the expected value of a table comparison was read from: one
     * exact match among the files the case itself opened, or nothing.
     */
    private fun fixturePathOf(
        failure: LuaUnitProtocol.Failure?,
        fixtures: List<String>
    ): String? {
        if (failure?.expected == null || failure.actual == null) {
            return null
        }
        return LuaUnitFixtureMatch.find(fixtures, failure.expected)
    }

    /**
     * The file a fixture reference of the protocol points at, in canonical
     * form. Resolved inside a read action: the lookup walks the project's PSI,
     * and the console events arrive on the process reader thread.
     */
    // ReadAction.computeBlocking exists only in IDEA 2026.2.
    @Suppress("DEPRECATION")
    private fun resolveFixture(reference: String): String? =
        com.intellij.openapi.application.ReadAction.compute<String?, RuntimeException> {
            resolveFixtureNow(reference)
        }

    private fun resolveFixtureNow(reference: String): String? {
        // The runner appends the line it was read at ("path:1"); a fixture is
        // a whole file, so the suffix goes away.
        val path = reference.replace(Regex(""":\d+$"""), "").trim()
        if (path.isEmpty()) {
            return null
        }
        val file = java.io.File(path)
        val resolved = if (file.isAbsolute) {
            file
        } else {
            // The case opens its files from the working directory of the
            // configuration, which is not always the project root.
            val base = configuration.workingDirOrDefault()
                ?: configuration.project.basePath
            base?.let { java.io.File(it, path) } ?: file
        }
        if (resolved.exists()) {
            return LuaUnitRunIndex.canonical(resolved.absolutePath)
        }
        return LuaUnitTestLocator().findFile(configuration.project, path)
            ?.let { LuaUnitRunIndex.canonical(it.path) }
    }

    /** One case of this run: its declaration line, result and fixtures. */
    private fun rememberCaseResult(
        suite: LuaUnitSuite,
        name: String,
        failure: LuaUnitProtocol.Failure?,
        fixtures: List<String>,
        fixturePath: String?
    ): LuaUnitRunIndex.CaseResult {
        // A file may keep an old copy of a test under `--[[ ... ]]` next to the
        // one that really runs; both carry the same LuaUnit name. The run's
        // case is the live one — a commented-out twin is never executed, so its
        // line must not get the result, the fixtures or the failure mark.
        val case = suite.cases.firstOrNull {
            !it.ignored && (it.name == name || it.displayName == name)
        } ?: suite.cases.firstOrNull { it.name == name || it.displayName == name }
        val testFile = LuaUnitRunIndex.canonical(absolutePathOf(suite.file))
        val result = runResults.getOrPut(key(testFile, name)) { LuaUnitRunIndex.CaseResult() }
        result.testFile = testFile
        result.caseName = name
        result.displayName = case?.displayName ?: name
        result.line = case?.source?.line ?: 1
        // A generated case is declared by the row of a data module, not by the
        // suite that runs it: the click must open the table the row is in.
        result.declarationFile = case?.source?.file
            ?.let { LuaUnitRunIndex.canonical(absolutePathOf(it)) }
            ?: testFile
        result.declarationLine = case?.source?.line ?: 1
        // The text of the declaration line ties the record to that very line:
        // a line rewritten later (or shifted onto a neighbour's) is not the
        // case this run measured, and its result is not shown there.
        result.declarationText = lineTextOf(result.declarationFile, result.declarationLine)
        result.generated = case?.generated == true
        result.failed = failure != null
        result.comparison = failure?.expected != null && failure.actual != null
        // LuaUnit's `ERROR` is the platform's "error", its `FAIL` is "failed":
        // the state is stored so a restored tree shows the same icon. A
        // comparison is "failed" whatever the status says — the tree shows the
        // not-equal mark and the diff, not the error circle.
        result.error = failure?.isError == true && !result.comparison
        // The fixtures are exactly what this run saw. A record of a previous
        // run must not carry over: a case that fails before it reads a file,
        // or a file taken out of the test's own reading, would keep a stale
        // fixture visible in its block. The list of one case lives in memory
        // per case (see [runResults]) and replaces the previous one whole.
        result.fixtures = fixtures.toMutableList()
        // The fixture the expected value was read from: found once, by the
        // caller, when the comparison panel was set up.
        result.fixturePath = fixturePath
        // The failing line of the trace is the assertion the test wrote, not
        // the declaration of the case: the editor marks that line and shows
        // the message there.
        result.errorFile = ""
        result.errorLine = 0
        result.errorText = ""
        result.message = ""
        result.expected = null
        result.actual = null
        result.stack = ArrayList()
        if (failure != null) {
            // The values are not stored in the workspace file (see the
            // @Transient fields of CaseResult): they live in memory for this
            // session, whole, so the diff shows the real difference instead of
            // the first 4000 characters.
            result.message = failure.message
            result.expected = failure.expected
            result.actual = failure.actual
            result.failureText = LuaUnitTrace.reasonText(failure.message, failure.trace ?: "").orEmpty()
            result.stack = failureStack(failure)
            failureSite(failure)?.let { (file, line) ->
                result.errorFile = file
                result.errorLine = line
                result.errorText = lineTextOf(file, line)
            } ?: run {
                // The trace had no frame of the project (a plain `error()` with
                // no file, say): the declaration is the nearest place to mark.
                result.errorFile = result.declarationFile
                result.errorLine = result.declarationLine
            }
        }
        return result
    }

    /** The first line of a failure message, trimmed: the diff panel shows the rest. */
    private fun shortMessage(message: String): String =
        message.lineSequence().firstOrNull()?.trim().orEmpty()

    /**
     * The files the setUp of [className] opened: a record of its own. The block
     * above `function <className>:setUp()` shows them, and a fixture's header
     * links to that method — the setup is not the case's own input.
     */
    fun onSetUpFixtures(
        suite: LuaUnitSuite,
        className: String,
        fixtures: List<String>
    ) = synchronized(lock) {
        nowOrDefer { onSetUpFixturesNow(suite, className, fixtures) }
    }

    private fun onSetUpFixturesNow(suite: LuaUnitSuite, className: String, fixtures: List<String>) {
        if (fixtures.isEmpty()) {
            return
        }
        val line = setUpLine(suite, className) ?: return
        val testFile = LuaUnitRunIndex.canonical(absolutePathOf(suite.file))
        val result = runResults.getOrPut(key(testFile, "$className.setUp")) {
            LuaUnitRunIndex.CaseResult()
        }
        result.testFile = testFile
        result.caseName = "$className.setUp"
        result.displayName = "setUp"
        result.declarationFile = testFile
        result.declarationLine = line
        result.line = line
        result.declarationText = lineTextOf(result.declarationFile, result.declarationLine)
        result.setup = true
        result.generated = false
        result.failed = false
        result.comparison = false
        result.error = false
        result.fixtures = fixtures.mapNotNull { resolveFixture(it) }.distinct().toMutableList()
    }

    /**
     * The record of the file itself: what it read while loading, and whether
     * it finished at all. A plain script — a file without a single test
     * function — runs entirely on load, and its fixtures and its result used
     * to be dropped: no case ever reported for it.
     *
     * <p>[completed] is the runner's own DONE marker: a file that was stopped
     * before it reported its end gets no green record (a colour would claim a
     * result that never came), unless its load fixtures are worth showing.
     */
    fun onFileFinished(
        suite: LuaUnitSuite,
        fixtures: List<String>,
        completed: Boolean
    ) = synchronized(lock) {
        nowOrDefer { rememberFileFinished(suite, fixtures, completed) }
    }

    private fun rememberFileFinished(suite: LuaUnitSuite, fixtures: List<String>, completed: Boolean) {
        // A suite with cases is coloured by its cases; the file record is only
        // for the things that have no case — the load fixtures of any file and
        // the result of a plain script.
        val worth = fixtures.isNotEmpty() || (completed && suite.cases.isEmpty())
        if (!worth) {
            return
        }
        val result = fileRecord(suite)
        result.fixtures = fixtures.mapNotNull { resolveFixture(it) }.distinct().toMutableList()
    }

    /**
     * The record of a file that failed before any case could start. It keeps
     * the message, the comparison (when the failure carried one) and the first
     * line as the place the editor marks.
     */
    private fun rememberFileFailure(suite: LuaUnitSuite, failure: LuaUnitProtocol.Failure) {
        val result = fileRecord(suite)
        result.failed = true
        result.comparison = failure.expected != null && failure.actual != null
        result.error = failure.isError && !result.comparison
        result.message = failure.message
        result.expected = failure.expected
        result.actual = failure.actual
        result.failureText = LuaUnitTrace.reasonText(failure.message, failure.trace ?: "").orEmpty()
        result.stack = failureStack(failure)
        // The traceback names the line of the file that threw (a plain script
        // runs on load, so there is no case to carry the place). The first
        // line is the fallback: a failure without a trace names no better
        // place than the start of the file.
        val site = failureSite(failure)
            ?: (result.declarationFile to 1)
        result.errorFile = site.first
        result.errorLine = site.second
        result.errorText = lineTextOf(site.first, site.second)
    }

    /**
     * The record that stands for the whole file: [LuaUnitRunIndex.FILE_RECORD],
     * marked as such, declared on the first line. It is created once per file
     * and then only updated — the load fixtures and a load failure arrive as
     * separate events.
     */
    private fun fileRecord(suite: LuaUnitSuite): LuaUnitRunIndex.CaseResult {
        val testFile = LuaUnitRunIndex.canonical(absolutePathOf(suite.file))
        val result = runResults.getOrPut(key(testFile, LuaUnitRunIndex.FILE_RECORD)) {
            LuaUnitRunIndex.CaseResult()
        }
        result.testFile = testFile
        result.caseName = LuaUnitRunIndex.FILE_RECORD
        if (result.displayName.isEmpty()) {
            result.displayName = suite.file.fileName.toString()
        }
        result.fileLevel = true
        result.declarationFile = testFile
        result.declarationLine = 1
        result.line = 1
        return result
    }

    /** The line of `function <className>:setUp(` in the suite's file, or null. */
    private fun setUpLine(suite: LuaUnitSuite, className: String): Int? {
        val text = LuaUnitTexts.read(suite.file) ?: return null
        val pattern = Regex(
            "(?m)^[ \\t]*function[ \\t]+" + Regex.escape(className) + "[ \\t]*[.:][ \\t]*setUp[ \\t]*\\("
        )
        val match = pattern.find(text) ?: return null
        return text.substring(0, match.range.first).count { it == '\n' } + 1
    }

    /**
     * The text of [line] (1-based) of the file at [path], trimmed; "" when
     * unreadable. Read inside a read action: the console events arrive on the
     * process reader thread, not on the EDT.
     */
    // ReadAction.computeBlocking exists only in IDEA 2026.2.
    @Suppress("DEPRECATION")
    private fun lineTextOf(path: String, line: Int): String =
        com.intellij.openapi.application.ReadAction.compute<String, RuntimeException> {
            lineTextNow(path, line)
        }

    private fun lineTextNow(path: String, line: Int): String {
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(path) ?: return ""
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            .getDocument(file) ?: return ""
        return LuaUnitCaseLines.lineText(document, line)
    }

    /**
     * A failure with the paths of its message and trace in the project-relative
     * form. The message of a failing `error()` names the chunk it was raised in,
     * and under the debugger Lua trims that absolute name to "..." plus its tail
     * (see [LuaUnitPaths]); the frames of the trace keep the same names. Both
     * the text of the node and the record of the run index get the normalized
     * form, so a click and an inlay resolve the file.
     */
    private fun normalizeFailure(failure: LuaUnitProtocol.Failure): LuaUnitProtocol.Failure {
        val project = configuration.project
        val message = LuaUnitPaths.normalize(project, failure.message)
        val trace = failure.trace?.let { LuaUnitPaths.normalize(project, it) }
        if (message == failure.message && trace == failure.trace) {
            return failure
        }
        return failure.copy(message = message, trace = trace)
    }

    /**
     * The root cause of a failure: the deepest position the trace names.
     *
     * <p>A plain failure is raised in its first frame — even when that frame is
     * a helper of the test (`assertMetrics`, `assert_called`): the line the
     * user wants is exactly the line that threw. A wrapped one is different:
     * the reason carries its own positions, outermost first
     * (`diam_common.lua:2982: hda_common.lua:34: here` — the catch site, then
     * the line that raised first), so the last of them is the root cause.
     */
    private fun failureSite(failure: LuaUnitProtocol.Failure): Pair<String, Int>? {
        val trace = failure.trace ?: ""
        LuaUnitTrace.rootCause(failure.message, trace)?.let { site ->
            resolveFixture(site.reference)?.let { return it to site.line }
        }
        // The root cause is outside the project (a C library, a file of another
        // checkout): the nearest user frame the editor can open is the place.
        for (entry in LuaUnitTrace.parse(trace)) {
            if (entry !is LuaUnitTrace.Entry.Frame) {
                continue
            }
            val file = resolveFixture(entry.site.reference) ?: continue
            return file to entry.site.line
        }
        return null
    }

    /**
     * The frames of the failure's traceback, the root cause first: the gutter
     * walks them upwards.
     *
     * <p>The error's own text is the deepest part of the stack: it nests its
     * reasons outermost first, so it is reversed — the line that raised first
     * comes first, the line that caught and re-raised it above, and the frames
     * of the traceback follow, in the order the traceback lists them. Nothing
     * is filtered out: the stack is exactly what the run reported.
     */
    private fun failureStack(failure: LuaUnitProtocol.Failure): MutableList<LuaUnitRunIndex.StackFrame> {
        val trace = failure.trace ?: return ArrayList()
        val entries = LuaUnitTrace.parse(trace)
        val stack = ArrayList<LuaUnitRunIndex.StackFrame>()
        val reasonSites = LuaUnitTrace.reasonSites(failure.message, trace)
        if (reasonSites.isNotEmpty()) {
            for (site in reasonSites.asReversed()) {
                addStackFrame(stack, site, null)
            }
        }
        for (entry in entries) {
            if (entry is LuaUnitTrace.Entry.Frame) {
                addStackFrame(stack, entry.site, entry.functionName)
            }
        }
        return stack
    }

    /**
     * Puts one frame of the stack when its file resolves. A frame the same as
     * the one above it (the error text repeated a position of the traceback)
     * is skipped.
     */
    private fun addStackFrame(
        stack: MutableList<LuaUnitRunIndex.StackFrame>,
        site: LuaUnitTrace.Site,
        functionName: String?
    ) {
        if (stack.size >= MAX_STACK_FRAMES) {
            return
        }
        val file = resolveFixture(site.reference) ?: return
        val previous = stack.lastOrNull()
        if (previous != null && previous.file == file && previous.line == site.line) {
            return
        }
        stack.add(LuaUnitRunIndex.StackFrame().also {
            it.file = file
            it.line = site.line
            it.text = lineTextOf(file, site.line).take(MAX_FRAME_TEXT)
            it.functionName = functionName ?: ""
        })
    }

    /** Hands the run's cases to the index and repaints everything that reads it. */
    private fun publishRunResults() {
        val results = ArrayList(runResults.values)
        if (results.isEmpty()) {
            return
        }
        val project = configuration.project
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                return@invokeLater
            }
            val log = com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
            val started = System.currentTimeMillis()
            publishAlarm.cancelAllRequests()
            // The run's first portion (or the whole run, when it was short
            // enough to have none) takes the number: the cases published
            // while it went keep it.
            val newRun = !progressPublished
            LuaUnitRunIndex.getInstance(project).publish(results, newRun = newRun)
            progressPublished = true
            log.info("publish: ${results.size} results")
            // The code vision, the inlay hints and the fixture panels are
            // cached per editor and know nothing about the index: each of them
            // is invalidated explicitly, or the marks keep the previous run's
            // state until the IDE is restarted.
            LuaUnitHighlights.finish(project)
            log.info("UI update requested in ${System.currentTimeMillis() - started} ms")
        }
    }


    fun onOutput(suite: LuaUnitSuite, caseName: String?, text: String, error: Boolean) {
        // The debugger loads a suite by its absolute path, and Lua trims a
        // long chunk name of a traceback to "..." plus its tail. The console
        // shows the same project-relative paths a run prints — see
        // [LuaUnitPaths] — so both executors read the same and the hyperlink
        // filter resolves every frame.
        // The reporter prints the error of a failed assertion whole, and that
        // text carries the block with the two compared values: the block is
        // carried by the failure of the protocol (the IDE shows it in the
        // diff), so it is cut out of the output — the user sees the message,
        // not the markers.
        val shown = markers.filter(LuaUnitPaths.normalize(configuration.project, text))
        val suiteKey = suite.key
        appendRunLog(shown)
        val chunkNo = outputChunkCount.incrementAndGet()
        if (chunkNo <= 30 || chunkNo % 500 == 0) {
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
                "output chunk #$chunkNo: case=${caseName ?: "-"} len=${shown.length} error=$error"
            )
        }
        val owner = when {
            caseName != null -> {
                lastCaseName = caseName
                traceTarget = null
                caseName
            }
            // A traceback of the case that has just failed arrives without a
            // name of its own (the case is already closed): it still belongs
            // to that case's output.
            error && shown.contains("stack traceback:") -> {
                traceTarget = lastCaseName
                traceTarget
            }
            traceTarget != null -> traceTarget
            else -> null
        }
        if (owner != null) {
            caseLogs.computeIfAbsent(owner) {
                java.util.Collections.synchronizedList(ArrayList())
            }.add(shown to error)
        }
        synchronized(lock) {
            nowOrDefer { appendOutputNow(suiteKey, caseName, shown, error) }
        }
        if (debug) {
            // A debug session's Console tab is the tests tree itself
            // ([LuaUnitDebugger.offerConsole]), so the node of the event above
            // already prints the text there: printing it into the session's
            // console as well showed every line twice. Only a session with a
            // console of its own (the bare mobdebug one) needs the copy.
            val session = com.intellij.xdebugger.XDebuggerManager
                .getInstance(configuration.project).currentSession
            val target = session?.consoleView
            if (target != null && target !== consoleView) {
                target.print(
                    shown,
                    if (error) ConsoleViewContentType.ERROR_OUTPUT else ConsoleViewContentType.NORMAL_OUTPUT
                )
            }
        }
    }

    /**
     * Cuts the `@@EMLUA_LUAUNIT_EXPECTED@@ … @@EMLUA_LUAUNIT_END@@` block out of
     * the reporter's output: the values are shown by the failure itself (the
     * diff panel, the editor hint), and the block would read as noise.
     *
     * <p>The output comes in chunks that may split a line, so a line is cut
     * only when it is complete.
     */
    private class MarkerFilter {
        private var inside = false

        fun filter(chunk: String): String {
            // The output arrives line by line (the converter appends the
            // newline): a piece without one is passed as it is, never held —
            // a held tail would be printed with the next case's output.
            val out = StringBuilder()
            var start = 0
            while (true) {
                val newline = chunk.indexOf('\n', start)
                if (newline < 0) {
                    if (!inside && start < chunk.length) {
                        out.append(chunk, start, chunk.length)
                    }
                    break
                }
                val line = chunk.substring(start, newline + 1)
                start = newline + 1
                when {
                    line.contains(LuaUnitProtocol.EXPECTED) -> inside = true
                    line.contains("@@EMLUA_LUAUNIT_END@@") -> inside = false
                    !inside -> out.append(line)
                }
            }
            return out.toString()
        }
    }

    private val markers = MarkerFilter()

    /** The node-taking half of [onOutput]: the text belongs to the node of its
      * case (or of its file), and the console of the tree prints it when that
      * node is shown. */
    private fun appendOutputNow(suiteKey: String, caseName: String?, text: String, error: Boolean) {
        val node = if (caseName != null) caseProxies[key(suiteKey, caseName)] else suiteById(suiteKey)?.proxy
        if (node != null) {
            printTo(node, text, error)
        } else {
            // The output has nobody to go to: say so, silently losing the
            // text of a case is what made the run's console empty.
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
                "output dropped: suite=$suiteKey case=${caseName ?: "-"} len=${text.length} error=$error"
            )
        }
    }

    /** Called when every suite of the run has finished. */
    var onAllSuitesFinished: (() -> Unit)? = null

    fun onSuiteFinished(suite: LuaUnitSuite) = synchronized(lock) {
        nowOrDefer { onSuiteFinishedNow(suite) }
    }

    private fun onSuiteFinishedNow(suite: LuaUnitSuite) {
        val proxy = suite.proxy
        if (proxy == null) {
            // Not of this run's tree: no node will ever take the finish.
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                .info("suite finish without a node: ${suite.key}")
            return
        }
        proxy.setFinished()
        finishedSuites++
        if (finishedSuites >= suites.size) {
            // A case that has not reported by now never will: LuaUnit never ran
            // it (the global _G-style tests and the like). The old runner
            // showed those as "skipped" — mark them not run, so they end up in
            // the totals instead of hanging "running" forever.
            for (proxy in caseProxies.values) {
                if (!proxy.isDefect && !proxy.isIgnored && !finishedCases.contains(proxy)) {
                    proxy.setTestIgnored("not run", "")
                }
            }
            // Every suite is done: close the sections too (an open group node
            // is painted as failed by the platform) and keep the root's name.
            for (section in sectionProxies) {
                section.setFinished()
            }
            // The suite-table groups live inside the file node and have no
            // event of their own: the end of the run closes them.
            for (group in classProxies) {
                group.setFinished()
            }
            // The totals line, the way a JUnit run ends: passed / failed /
            // ignored, each block only when it is not empty.
            var passed = 0
            var failed = 0
            var ignoredCount = 0
            var millis = 0L
            for (proxy in caseProxies.values) {
                when {
                    proxy.isIgnored -> ignoredCount++
                    proxy.isDefect -> failed++
                    else -> passed++
                }
                proxy.duration?.let { millis += it }
            }
            // The summary line, in one wording everywhere it is shown: the
            // status line under the tree and the root's title. "1 test
            // failed, 520 passed, 5 ignored  521 tests total, 512 ms". The
            // status line itself is written from onTestingFinished — after
            // the platform's own final redraw of it.
            val summary = summaryLine(passed, failed, ignoredCount, millis)
            if (summary.isNotEmpty()) {
                appendRunLog(summary + "\n")
            }
            root?.setFinished()
            val title = if (summary.isEmpty()) "Lua tests" else "Lua tests — $summary"
            root?.setPresentableName(title)
            // The SM runner renames the root when the process ends ("Terminated"):
            // set the totals once more after that.
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                root?.setPresentableName(title)
            }
            // The counters follow the final states of the cases as well.
            updateGroupCounts()
            // One line per group in the log: what the counter itself sees —
            // a group claiming "(0)" with a green case inside means the walk
            // lost the node, and this is the fastest way to see it.
            for ((proxy, label) in groupLabels) {
                com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
                    .info("group counters: $label ${countSuffix(proxy)}")
            }
            // The status line: written here and not from a bus event, for the
            // suites are plain Lua processes the platform does not parse —
            // this is the only "the run is over" moment there is.
            showStatusLine()
            // Everything the editor shows about the run is written at once,
            // when the run is really over: the case records, the code vision
            // of the tests, the panels of the fixtures and the tree colours.
            publishRunResults()
            onAllSuitesFinished?.invoke()
        }
    }

    /**
     * The newline a chunk ends with is deferred: the failure a case ends with
     * is printed by the platform with a newline of its own, and a trailing
     * newline here would leave an empty line between the output and it. The
     * deferred newline is prepended to the node's next chunk instead, so a
     * stream of chunks reads the same as before.
     */
    private val pendingNewlines: MutableMap<SMTestProxy, Boolean> =
        java.util.Collections.synchronizedMap(java.util.IdentityHashMap())

    /**
     * Appends a chunk to a node's own output. The key selects the stream, so
     * the console can colour stderr differently from stdout. The chunk keeps
     * one deferred newline at most (see [pendingNewlines]).
     */
    private fun printTo(node: SMTestProxy, text: String, error: Boolean) {
        var body = text
        if (pendingNewlines.remove(node) == true && body.isNotEmpty()) {
            body = "\n$body"
        }
        val endsWithNewline = body.endsWith("\n")
        if (endsWithNewline) {
            body = body.removeSuffix("\n")
        }
        node.addOutput(body, if (error) SuiteOutputKeys.STDERR else SuiteOutputKeys.STDOUT)
        if (endsWithNewline && body.isNotEmpty()) {
            pendingNewlines[node] = true
        }
    }

    /** Appends a chunk to the run's log, keeping it within [RUN_LOG_LIMIT]. */
    private fun appendRunLog(text: String) {
        if (text.isEmpty()) {
            return
        }
        synchronized(runLog) {
            runLog.append(text)
            if (runLog.length > RUN_LOG_LIMIT) {
                runLog.delete(0, runLog.length - RUN_LOG_LIMIT / 2)
            }
        }
    }

    /** The whole output of the run, as the state window's console shows it. */
    fun runLogText(): String = synchronized(runLog) { runLog.toString() }

    /**
     * The path of the case, outward: the case's own name first, then the
     * labels of the groups its node is nested in, nearest first, up to the
     * outermost one — `CCC < BBB < AAA`. Null when the case has no node in
     * the tree.
     */
    fun casePathText(caseName: String): String? {
        val proxy = runCatching {
            caseProxies.values.firstOrNull {
                it.name == caseName || it.name.endsWith(".$caseName")
            } ?: caseNodes.values.firstOrNull {
                it.name == caseName || it.name.endsWith(".$caseName")
            }
        }.getOrNull() ?: return null
        val parts = ArrayList<String>()
        var group = proxy.parent
        while (group != null) {
            val label = groupLabels[group]
            if (label != null) {
                parts.add(label)
            }
            group = group.parent
        }
        val ownName = caseTexts[proxy]?.name ?: proxy.name
        parts.add(0, ownName)
        return parts.joinToString(" < ")
    }

    /** The output of one case: chunks in order, each with its stream. */
    fun caseOutput(caseName: String): List<Pair<String, Boolean>> {
        caseLogs[caseName]?.let { return it.toList() }
        // The runner's event carries the full name (`TestSuite.test_x`), while
        // a snapshot may name the case by its method: match the tail as well.
        val key = caseLogs.keys.firstOrNull {
            it.endsWith(".$caseName") || caseName.endsWith(".$it")
        } ?: run {
            com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
                "state console: no output for '$caseName', keys=${caseLogs.keys.take(6)}"
            )
            return emptyList()
        }
        return caseLogs[key]?.toList() ?: emptyList()
    }

    /**
     * The run's summary in the agreed wording:
     * `1 test failed, 520 passed, 5 ignored  521 tests total, 512 ms`.
     * A block that is zero is dropped; a run with nothing to count says so.
     */
    private fun summaryLine(passed: Int, failed: Int, ignored: Int, millis: Long): String {
        val parts = ArrayList<String>()
        if (failed > 0) parts.add("${plural(failed, "test")} failed")
        if (passed > 0) parts.add("$passed passed")
        if (ignored > 0) parts.add("$ignored ignored")
        if (parts.isEmpty()) {
            return "no tests"
        }
        val total = passed + failed + ignored
        return parts.joinToString(", ") + "  ${plural(total, "test")} total, $millis ms"
    }

    private fun plural(count: Int, word: String): String =
        "$count $word" + (if (count == 1) "" else "s")

    companion object {
        /** How much of the run's output the log keeps: the tail wins. */
        private const val RUN_LOG_LIMIT = 4 * 1024 * 1024

        /**
         * The console of the last run of a project: the editor's choice of the
         * case (the caret on a line of one failure) selects its
         * node in that console's tree.
         */
        private val CONSOLES =
            java.util.concurrent.ConcurrentHashMap<Project, java.lang.ref.WeakReference<LuaUnitTestConsole>>()

        /** The console that owns a tree: the context menu and F4 come from it. */
        private val CONSOLES_BY_TREE = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<javax.swing.JTree, java.lang.ref.WeakReference<LuaUnitTestConsole>>()
        )

        /** The console of [tree], when the tree belongs to a LuaUnit run. */
        fun consoleFor(tree: javax.swing.JTree): LuaUnitTestConsole? = CONSOLES_BY_TREE[tree]?.get()

        /** The console of the project's latest run: the toolbar of its tab. */
        fun consoleForProject(project: Project): LuaUnitTestConsole? = CONSOLES[project]?.get()

        /**
         * Selects the tree node of the case behind [key] in the project's last
         * run — the node the reader would select with a click in the tests
         * tree. A case the run does not show (a filtered one, or a run of
         * another project) is left alone.
         */
        fun selectCase(project: Project, key: String) {
            val console = CONSOLES[project]?.get() ?: return
            console.selectCaseInTree(key)
        }

        /** The keys that move the selection in the tree and, with it, the editor. */
        private val NAVIGATION_KEYS = setOf(
            java.awt.event.KeyEvent.VK_UP,
            java.awt.event.KeyEvent.VK_DOWN,
            java.awt.event.KeyEvent.VK_HOME,
            java.awt.event.KeyEvent.VK_END,
            java.awt.event.KeyEvent.VK_PAGE_UP,
            java.awt.event.KeyEvent.VK_PAGE_DOWN
        )

        /** How many frames of a failure a run keeps for the call-stack marks. */
        private const val MAX_STACK_FRAMES = 50

        /** How much of a frame's line text is kept to follow it through edits. */
        private const val MAX_FRAME_TEXT = 200

        /** Green "PASSED" text of a successful case. */
        private val PASSED_CONTENT_TYPE = ConsoleViewContentType(
            "luaunit.passed",
            com.intellij.openapi.editor.markup.TextAttributes(
                java.awt.Color(0x08, 0x8B, 0x08), null, null, null,
                java.awt.Font.PLAIN
            )
        )

        /** The suites of a discovered tree, in console order. */
        fun suitesOf(configuration: LuaUnitRunConfiguration, tree: LuaUnitNode.Root): List<LuaUnitSuite> {
            val list = ArrayList<LuaUnitSuite>()
            // A one-case run shows that one case, not the whole file: the tree
            // would report every case of the file otherwise.
            val singleCase = configuration.scopeKind == LuaUnitRunConfiguration.Kind.CASE
            val wanted = configuration.scopeName
            for (section in tree.sections) {
                for (suite in section.suites) {
                    val cases = if (singleCase && wanted != null) {
                        // A one-case scope names the case itself; a suite scope
                        // (the gutter icon on `Suite = {}`) names the table its
                        // cases are declared on, so the prefix keeps them all.
                        // Both shapes filter the discovered cases — never the
                        // file's whole list.
                        suite.cases.filter {
                            it.name == wanted || it.name.startsWith("$wanted.") ||
                                it.displayName == wanted
                        }
                    } else {
                        suite.cases
                    }
                    list.add(LuaUnitSuite(
                        section.title.ifEmpty { null },
                        suite.file,
                        suite.displayName,
                        cases,
                        configuration.casePattern.takeIf { singleCase }
                    ))
                }
            }
            return list
        }
    }
}

/** The pseudo-frame a fixture is printed as: `at fixture(path:line)`. */
object SuiteOutputKeys {

    /** Keys of the two output streams of a node: the console colours them. */
    val STDOUT: Key<Unit> = Key.create("LuaUnit.stdout")
    val STDERR: Key<Unit> = Key.create("LuaUnit.stderr")

    /** The green "PASSED" line of a successful case. */
    val PASSED: Key<Unit> = Key.create("LuaUnit.passed")

    init {
        com.intellij.execution.ui.ConsoleViewContentType.registerNewConsoleViewType(
            PASSED,
            com.intellij.execution.ui.ConsoleViewContentType(
                "luaunit.passed",
                com.intellij.openapi.editor.markup.TextAttributes(
                    java.awt.Color(0x08, 0x8B, 0x08), null, null, null, java.awt.Font.PLAIN
                )
            )
        )
        // An unregistered key prints as "Unregistered" and the output of the
        // node may be dropped: map both streams onto real content types.
        com.intellij.execution.ui.ConsoleViewContentType.registerNewConsoleViewType(
            STDOUT, com.intellij.execution.ui.ConsoleViewContentType.NORMAL_OUTPUT
        )
        com.intellij.execution.ui.ConsoleViewContentType.registerNewConsoleViewType(
            STDERR, com.intellij.execution.ui.ConsoleViewContentType.ERROR_OUTPUT
        )
    }

    /**
     * The files the case opened, as a block of its own:
     *
     * ```
     * fixtures:
     *     tests/resources/...
     * ```
     *
     * <p>The paths stay `file:line` references the console filter turns into
     * links; the ":1" of a first line is dropped, it says nothing.
     */
    fun fixturesBlock(fixtures: List<String>): String {
        if (fixtures.isEmpty()) {
            return ""
        }
        return "fixtures:\n" + fixtures.joinToString("") { reference ->
            val path = reference.substringBeforeLast(':')
            val line = reference.substringAfterLast(':', "1").toIntOrNull() ?: 1
            val at = if (line > 1) "$path:$line" else path
            "\t$at\n"
        }
    }
}
