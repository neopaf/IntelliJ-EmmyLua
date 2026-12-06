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

import com.intellij.execution.ExecutionException
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.impl.XDebugSessionImpl
import com.intellij.xdebugger.impl.frame.XDebuggerFramesList
import com.tang.intellij.lua.debugger.LuaExecutionStack
import com.tang.intellij.lua.debugger.LuaSuspendContext

/**
 * The states captured for the failed cases of LuaUnit runs, and the debug
 * window that shows them.
 *
 * <p>A run keeps one snapshot per case, keyed the same way the run index keys
 * a case (`canonical test file + \0 + case name`), so the click on a tree node
 * finds the state of exactly that case. The states are stored in the project's
 * workspace file: the tab of the last run is rebuilt after a restart
 * ([LuaUnitRestoredRun]), and its failed cases stay clickable — a snapshot
 * kept only in memory would make the restored tab a dead one.
 *
 * <p>What is kept is the runner's own JSON (see `emmylua_luaunit.lua`), not
 * the parsed model: the model is built on the first click and follows the
 * limits the runner already applied. The total size is bounded; the oldest
 * states of a long red run go away first.
 *
 * <p>The debug window is one per project and is reused: the first click opens
 * it, every next click swaps the suspend context for the clicked case. The
 * process behind it is not a real one — there is nothing to run or step — it
 * only gives the platform the Frames and Variables panels they expect.
 */
@State(name = "LuaUnitSnapshots", storages = [Storage("luaunit-snapshots.xml")])
@Service(Service.Level.PROJECT)
class LuaUnitSnapshots(private val project: Project) :
    PersistentStateComponent<LuaUnitSnapshots.State>, Disposable {

    /** What the workspace file keeps: the captured states of the last run. */
    class State {
        var cases: MutableList<Entry> = ArrayList()
    }

    /** One captured case. The key is `file + \0 + caseName`; the [json] is the
     *  runner's snapshot, [baseDir] is what its relative frame files resolve
     *  against. */
    class Entry {
        var file: String = ""
        var caseName: String = ""

        /** The name of the innermost frame, when the runner could not name it
         *  (a generated case is known by its data row, not by a function). */
        var fallback: String = ""
        var baseDir: String = ""
        var json: String = ""
        /** The raw output of the case, chunk by chunk with its stream, as JSON. */
        var output: String = ""
        /** The failure of the case in the shape every console prints it: the
         * message, then the traceback the state carries (only the frames for
         * a comparison, the whole trace otherwise). */
        var failMessage: String = ""
        var failExpected: String? = null
        var failActual: String? = null
        var failTrace: String? = null
        var failError: Boolean = false
        /** The fixture the expected value was read from, when it is known. */
        var failFixturePath: String = ""
        var time: Long = 0L
    }

    /** Everything the consoles show about one case: its raw output and its
     * failure. One model behind the run's tree, the restored tab and the
     * state window, so the three render the same text. */
    class CaseLog {
        var chunks: List<Pair<String, Boolean>> = emptyList()
        var message: String = ""
        var expected: String? = null
        var actual: String? = null
        /** The trace the failure's state carries: only the frames for a
         * comparison, the whole trace otherwise. */
        var trace: String? = null
        var error: Boolean = false
        /** The fixture the expected value was read from, when it is known. */
        var fixturePath: String? = null

        val isComparison: Boolean get() = expected != null && actual != null

        /** The block a comparison shows instead of a raw trace: the two
         * values, then the frames of the traceback. */
        fun valuesText(): String? {
            if (!isComparison) {
                return trace
            }
            return buildString {
                append("expected: ").append(expected)
                append('\n')
                append("actual: ").append(actual)
                if (!trace.isNullOrBlank()) {
                    append('\n').append(trace)
                }
            }
        }
    }

    private val log = com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit")
    private val lock = Any()

    private var state = State()

    /** The parsed states, built lazy: [LuaUnitSnapshot] is not persisted. */
    private val parsed = HashMap<String, LuaUnitSnapshot>()

    private var session: XDebugSession? = null

    /** The tab of [session]; a session has no public getter that survives a rename. */
    private var descriptor: com.intellij.execution.ui.RunContentDescriptor? = null

    /** True once the frames list of the tab follows a single click. */
    private var framesHooked = false

    /** The tab listener that watches the state tab being closed by the reader. */
    private var tabCloseListener: com.intellij.ui.content.ContentManagerListener? = null

    /** True while the session is stopped right after the state is shown. */
    private var autoStopped = false

    /** The case the window shows now: the toolbar's "Debug This Test" runs it. */
    @Volatile
    private var currentFile: String = ""
    @Volatile
    private var currentCaseName: String = ""

    /** "Debug This Test" of the state window: the same case, under the real
     *  debugger, from its beginning. */
    val debugAction: com.intellij.openapi.actionSystem.AnAction =
        object : com.intellij.openapi.actionSystem.AnAction(
            "Debug This Test",
            "Run the test shown here under the Lua debugger",
            com.intellij.icons.AllIcons.Actions.StartDebugger
        ) {
            override fun getActionUpdateThread() =
                com.intellij.openapi.actionSystem.ActionUpdateThread.EDT

            override fun update(event: com.intellij.openapi.actionSystem.AnActionEvent) {
                event.presentation.isEnabled =
                    currentFile.isNotEmpty() && currentCaseName.isNotEmpty()
            }

            override fun actionPerformed(event: com.intellij.openapi.actionSystem.AnActionEvent) {
                debugCurrent()
            }
        }

    /** Remembers the state of a case; a rerun replaces the previous one. */
    fun put(
        file: String,
        caseName: String,
        fallback: String,
        baseDir: String?,
        json: String
    ) {
        synchronized(lock) {
            val key = keyOf(file, caseName)
            state.cases.removeAll { keyOf(it.file, it.caseName) == key }
            parsed.remove(key)
            state.cases.add(Entry().also {
                it.file = file
                it.caseName = caseName
                it.fallback = fallback
                it.baseDir = baseDir.orEmpty()
                it.json = json
                val chunks = caseOutputChunks(caseName)
                it.output = encodeOutput(chunks)
                it.failMessage = ""
                it.failExpected = null
                it.failActual = null
                it.failTrace = null
                it.failError = false
                it.failFixturePath = ""
                log.info("state output saved: ${chunks.sumOf { it.first.length }} chars for '$caseName'")
                it.time = System.currentTimeMillis()
            })
            trim()
        }
    }

    /** The output the run holds for [caseName], if any. */
    private fun caseOutputChunks(caseName: String): List<Pair<String, Boolean>> {
        val console = LuaUnitTestConsole.consoleForProject(project) ?: return emptyList()
        return runCatching { console.caseOutput(caseName) }.getOrDefault(emptyList())
    }

    /** Shows the whole case log in the tab's console: output, failure, diff. */
    private fun fillConsole(session: XDebugSession) {
        val view = session.consoleView as? com.intellij.execution.impl.ConsoleViewImpl ?: return
        view.clear()
        val log = currentCaseLog() ?: return
        val hasFailure = log.isComparison || log.message.isNotEmpty() || !log.trace.isNullOrEmpty()
        // The failure is printed by the platform's own state, which starts
        // with a newline of its own — the last dangling newline of the log is
        // left to it, the way the node writer of the run does (see
        // [LuaUnitTestConsole.printTo]).
        log.chunks.forEachIndexed { index, chunk ->
            var text = chunk.first
            if (hasFailure && index == log.chunks.lastIndex && text.endsWith("\n")) {
                text = text.removeSuffix("\n")
            }
            view.print(text, contentType(chunk.second))
        }
        if (!hasFailure) {
            return
        }
        val printer = ConsolePrinter(view, diffLink())
        if (log.isComparison) {
            // The same state the run's node carries: the same link, the same
            // blank line after it, the same newline in front of the trace.
            com.intellij.execution.testframework.sm.runner.states.TestComparisonFailedState(
                log.message,
                log.valuesText().orEmpty(),
                log.actual.orEmpty(),
                log.expected.orEmpty(),
                false,
                null,
                log.fixturePath
            ).printOn(printer)
        } else {
            com.intellij.execution.testframework.sm.runner.states.TestFailedState(
                log.message,
                log.trace
            ).printOn(printer)
        }
    }

    /**
     * Opens the diff of the failure of the case the window shows: the same
     * opener the run's editor integrations use — the fixture's file as the
     * Expected side, the actual value rendered like the fixture.
     */
    private fun diffLink(): com.intellij.execution.filters.HyperlinkInfo =
        object : com.intellij.execution.filters.HyperlinkInfo {
            override fun navigate(project: com.intellij.openapi.project.Project) {
                val record = LuaUnitRunIndex.getInstance(project)
                    .caseByKey(keyOf(currentFile, currentCaseName)) ?: return
                LuaUnitFailureInlayHints.showFailureDetails(project, record)
            }
        }

    /** The [com.intellij.execution.testframework.Printer] over the state
     *  window's console: everything the platform's failure states print.
     *  The diff link the platform's state prints is replaced by [diffLink] —
     *  one opener everywhere, the same as the tree and the inlay use. */
    private class ConsolePrinter(
        private val view: com.intellij.execution.impl.ConsoleViewImpl,
        private val diffLink: com.intellij.execution.filters.HyperlinkInfo?
    ) : com.intellij.execution.testframework.Printer {
        override fun print(
            text: String,
            contentType: com.intellij.execution.ui.ConsoleViewContentType
        ) {
            view.print(text, contentType)
        }

        override fun printHyperlink(
            text: String,
            info: com.intellij.execution.filters.HyperlinkInfo
        ) {
            if (diffLink != null && text.contains("difference", ignoreCase = true)) {
                view.printHyperlink(text, diffLink)
            } else {
                view.printHyperlink(text, info)
            }
        }

        override fun printWithAnsiColoring(text: String, key: com.intellij.openapi.util.Key<*>) {
            view.print(
                text,
                if (key == com.intellij.execution.process.ProcessOutputTypes.STDERR) {
                    com.intellij.execution.ui.ConsoleViewContentType.ERROR_OUTPUT
                } else {
                    com.intellij.execution.ui.ConsoleViewContentType.NORMAL_OUTPUT
                }
            )
        }

        override fun mark() = Unit

        override fun onNewAvailable(printable: com.intellij.execution.testframework.Printable) = Unit
    }

    private fun contentType(error: Boolean): com.intellij.execution.ui.ConsoleViewContentType =
        if (error) {
            com.intellij.execution.ui.ConsoleViewContentType.ERROR_OUTPUT
        } else {
            com.intellij.execution.ui.ConsoleViewContentType.NORMAL_OUTPUT
        }

    /** The output of a case, as persisted with its snapshot. */
    private fun encodeOutput(chunks: List<Pair<String, Boolean>>): String {
        if (chunks.isEmpty()) {
            return ""
        }
        var total = 0
        val array = com.google.gson.JsonArray()
        for ((text, error) in chunks) {
            if (total > MAX_OUTPUT_CHARS) {
                break
            }
            total += text.length
            val item = com.google.gson.JsonObject()
            item.addProperty("t", text)
            item.addProperty("e", error)
            array.add(item)
        }
        return array.toString()
    }

    /**
     * Saves the failure of a case in the shape every console prints it: the
     * same fields feed the node of a restored tab and the state window, so
     * the three views cannot drift apart.
     */
    fun saveCaseLog(
        caseName: String,
        message: String,
        expected: String?,
        actual: String?,
        trace: String?,
        error: Boolean,
        fixturePath: String?
    ) {
        synchronized(lock) {
            for (entry in state.cases) {
                if (entry.caseName != caseName &&
                    !entry.caseName.endsWith(".$caseName") &&
                    !caseName.endsWith(".${entry.caseName}")
                ) {
                    continue
                }
                entry.failMessage = message
                entry.failExpected = expected
                entry.failActual = actual
                entry.failTrace = trace
                entry.failError = error
                entry.failFixturePath = fixturePath.orEmpty()
            }
        }
        log.info(
            "state failure saved: '$caseName' message=${message.length} trace=${trace?.length ?: 0}"
        )
    }

    /** The saved log of a case, by the key the run index uses. */
    fun caseLogOf(file: String, caseName: String): CaseLog? {
        val entry = outputEntryOf(file, caseName) ?: return null
        return logOf(entry)
    }

    private fun logOf(entry: Entry): CaseLog = CaseLog().apply {
        chunks = decodeOutput(entry.output)
        message = entry.failMessage
        expected = entry.failExpected
        actual = entry.failActual
        trace = entry.failTrace
        error = entry.failError
        fixturePath = entry.failFixturePath.ifEmpty { null }
    }

    /** The log of the case the window shows now: the snapshot's, or the live
     * run's output when the case has no snapshot yet. */
    fun currentCaseLog(): CaseLog? {
        entryOf(keyOf(currentFile, currentCaseName))?.let { return logOf(it) }
        val console = LuaUnitTestConsole.consoleForProject(project) ?: return null
        val chunks = runCatching { console.caseOutput(currentCaseName) }
            .getOrDefault(emptyList())
        if (chunks.isEmpty()) {
            return null
        }
        return CaseLog().apply { this.chunks = chunks }
    }

    private fun decodeOutput(json: String): List<Pair<String, Boolean>> {
        if (json.isEmpty()) {
            return emptyList()
        }
        return runCatching {
            com.google.gson.JsonParser().parse(json).asJsonArray.map {
                val item = it.asJsonObject
                item.get("t").asString to item.get("e").asBoolean
            }
        }.getOrDefault(emptyList())
    }

    private fun outputEntryOf(file: String, caseName: String): Entry? {
        entryOf(keyOf(file, caseName))?.let { return it }
        // The key did not match: the file of the snapshot may differ from the
        // record's (a different case of a data table, a moved suite). The
        // case name alone is exact enough for the console of one run.
        return synchronized(lock) {
            state.cases.firstOrNull {
                it.caseName == caseName ||
                    it.caseName.endsWith(".$caseName") ||
                    caseName.endsWith(".${it.caseName}")
            }
        }
    }

    /** The state captured for the case behind [key], if there is one. */
    fun get(key: String): LuaUnitSnapshot? = entryOf(key)?.let { snapshotOf(key, it) }

    private fun entryOf(key: String): Entry? = synchronized(lock) {
        state.cases.firstOrNull { keyOf(it.file, it.caseName) == key }
    }

    private fun snapshotOf(key: String, entry: Entry): LuaUnitSnapshot? = synchronized(lock) {
        parsed[key]?.let { return it }
        val snapshot = LuaUnitSnapshot.parse(entry.json, entry.baseDir.ifEmpty { null })
        if (snapshot != null) {
            parsed[key] = snapshot
        }
        snapshot
    }

    /**
     * Forgets the state of one case: a case that passed in a run no longer
     * shows the state of its last failure. Other cases keep theirs — a run of
     * one case must not wipe the states a previous full run left for the tab
     * that is still open.
     */
    fun remove(file: String, caseName: String) {
        synchronized(lock) {
            val key = keyOf(file, caseName)
            state.cases.removeAll { keyOf(it.file, it.caseName) == key }
            parsed.remove(key)
        }
    }

    /** The latest run started: its cases replace the previous states whole. */
    fun reset() {
        synchronized(lock) {
            state.cases.clear()
            parsed.clear()
        }
        closeSession()
    }

    /**
     * Shows the state of the case behind [key] in the debug window.
     *
     * <p>The window is created on the first call and the suspend context is
     * updated on every next one. Unlike a real debug session, the window does
     * not belong to a running process, so it is never "stopped" by the run:
     * it stays until the reader closes it or a new run replaces the states.
     */
    fun show(key: String) {
        val entry = entryOf(key)
        val snapshot = entry?.let { snapshotOf(key, it) }
        if (entry == null || snapshot == null) {
            log.info("snapshot show: no state for key=$key")
            return
        }
        log.info("snapshot show: ${snapshot.caseName} frames=${snapshot.frames.size}")
        // A state written by an earlier build may carry no fallback: the
        // case's own name is the answer then.
        currentFile = entry.file
        currentCaseName = entry.caseName
        val fallback = entry.fallback.ifEmpty { snapshot.caseName }
        val existing = session
        if (existing != null) {
            update(existing, snapshot, fallback)
            return
        }
        try {
            // The name of the tab is the case: the tab is reused, and the
            // content is renamed on every click (see [renameTab]).
            val started = XDebuggerManager.getInstance(project).startSessionAndShowTab(
                snapshot.caseName.ifEmpty { SESSION_NAME },
                null,
                object : XDebugProcessStarter() {
                    override fun start(session: XDebugSession): XDebugProcess =
                        LuaUnitSnapshotProcess(session) { forget(it) }
                }
            )
            session = started
            // The newer platform is in split debugger mode: the deprecated
            // `runContentDescriptor` does not return there — it throws. The
            // contents are matched by name instead, on every platform.
            descriptor = (runCatching { started.runContentDescriptor }.getOrNull()
                ?: com.intellij.execution.ui.RunContentManager.getInstance(project)
                    .allDescriptors.firstOrNull { it.displayName == started.sessionName })
                ?: com.intellij.execution.ui.RunContentManager.getInstance(project)
                    .allDescriptors.lastOrNull()
            started.setPauseActionSupported(false)
            update(started, snapshot, fallback)
        } catch (e: ExecutionException) {
            log.error(e)
            com.intellij.notification.Notifications.Bus.notify(
                com.intellij.notification.Notification(
                    SESSION_NAME,
                    SESSION_NAME,
                    "The state at failure cannot be shown: ${e.message}",
                    com.intellij.notification.NotificationType.ERROR
                ),
                project
            )
        } catch (e: Throwable) {
            log.error("snapshot window", e)
        }
    }

    private fun update(session: XDebugSession, snapshot: LuaUnitSnapshot, fallbackName: String) {
        // The same sequence the live Emmy debugger uses on a break
        // (EmmyDebugProcessBase.onBreak): the pause is announced later, on the
        // EDT, when the tab of the session exists, and the execution point is
        // shown right after it. A synchronous positionReached runs before the
        // tab is built and leaves its panels on the empty placeholder.
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                return@invokeLater
            }
            // The tab is reused for the next case: its console follows the
            // case the window shows now, not the one it was created for.
            fillConsole(session)
            val title = tabTitleOf(snapshot.caseName)
            val descriptor = descriptorOf(session)
            if (descriptor != null) {
                hookFramesList(descriptor)
                hideEvaluateField(session)
                hideThreadsChooser(session)
                renameTab(descriptor, title)
            }
            val caseKey = keyOf(currentFile, currentCaseName)
            val record = LuaUnitRunIndex.getInstance(project).caseByKey(caseKey)
            val declaration = record?.let {
                (it.declarationFile.ifEmpty { it.testFile }) to it.declarationLine
            }
            val stack = LuaExecutionStack(
                LuaUnitSnapshotFrames.of(project, snapshot, fallbackName, declaration)
            )
            session.positionReached(LuaSuspendContext(stack))
            session.showExecutionPoint()
            // The Variables panel builds its rows lazily, after the position:
            // the evaluate field may not exist before this point.
            hideEvaluateField(session)
            // A reused window may be behind another tab or hidden: the click
            // brings it to the front, as a click on the case of a live
            // debugger does.
            if (descriptor != null) {
                com.intellij.execution.ui.RunContentManager.getInstance(project).toFrontRunContent(
                    com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),
                    descriptor
                )
                watchTabClose(descriptor)
                stripRunActionsOfWindow(descriptor)
            }
            // The frames content is the window's subject: select it here and
            // keep selecting for a while — on a fresh session the tab is laid
            // out later, and the platform's own selection (the console, on the
            // newer platform) lands after that.
            runCatching { selectFrames(session) }
                .onFailure { log.warn("state frames not selected: ${it.message}", it) }
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    runCatching { selectFrames(session) }
                        .onFailure { log.warn("state frames not selected: ${it.message}", it) }
                    hideEvaluateField(session)
                    descriptorOf(session)?.let {
                        // The content of a fresh session joins the tool window
                        // after the first tick: it is titled here too, or the
                        // tab keeps the plain case name.
                        runCatching { renameTab(it, title) }
                        stripRunActionsOfWindow(it)
                    }
                    selectFramesLater(session, title = title)
                }
            }
        }
    }

    /**
     * The name of the tab: the group and the test the frames belong to.
     *
     * <p>A session has no public API for its tab name (the descriptor's setter
     * is protected), so the content of the run tool window is found by the
     * descriptor's component and renamed. The debug window is one per project
     * and is reused, so its name follows the clicked case.
     */
    private fun descriptorOf(session: XDebugSession): com.intellij.execution.ui.RunContentDescriptor? {
        val all = com.intellij.execution.ui.RunContentManager.getInstance(project).allDescriptors
        descriptor?.takeIf { candidate -> all.any { it === candidate } }?.let { return it }
        // Split debugger mode: the deprecated getter throws instead of
        // returning — guard it and fall back to the content found by name.
        runCatching { session.runContentDescriptor }.getOrNull()
            ?.takeIf { found -> all.any { it === found } }?.let { return it }
        return all.firstOrNull { it.displayName == session.sessionName }
    }

    /**
     * The title of the state tab: the case's name first, then the groups it
     * is nested in, outward — `CCC < BBB < AAA`. The case's name alone when
     * the tree of the run is not around.
     */
    private fun tabTitleOf(caseName: String): String {
        if (caseName.isEmpty()) {
            return caseName
        }
        val console = LuaUnitTestConsole.consoleForProject(project) ?: return caseName
        val path = runCatching { console.casePathText(caseName) }.getOrNull()
        return path ?: caseName
    }

    private fun renameTab(descriptor: com.intellij.execution.ui.RunContentDescriptor, caseName: String) {
        if (caseName.isEmpty()) {
            return
        }
        val toolWindow = com.intellij.execution.ui.RunContentManager.getInstance(project)
            .getToolWindowByDescriptor(descriptor)
            ?: return
        val content = toolWindow.contentManager.contents
            .firstOrNull { it.component === descriptor.component }
            ?: toolWindow.contentManager.contents.firstOrNull { it.displayName == descriptor.displayName }
            ?: return
        log.info("snapshot tab: '${content.displayName}' -> '$caseName'")
        content.displayName = caseName
    }

    /**
     * A single click on a frame opens its source, as a click on a test case
     * opens the case: the platform opens it on a double click only in the
     * frames list of this UI, and the reader should not have to click twice.
     */
    private fun hookFramesList(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        if (framesHooked) {
            return
        }
        val list = findFramesList(descriptor.component)
        if (list == null) {
            return
        }
        framesHooked = true
        list.addListSelectionListener { event ->
            if (event.valueIsAdjusting) {
                return@addListSelectionListener
            }
            val frame = (list as? XDebuggerFramesList)?.selectedFrame
                ?: (list.selectedValue as? com.intellij.xdebugger.frame.XStackFrame)
                ?: return@addListSelectionListener
            val position = frame.sourcePosition ?: return@addListSelectionListener
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    position.createNavigatable(project).navigate(false)
                }
            }
        }
    }

    private fun findFramesList(component: java.awt.Component?): com.intellij.xdebugger.impl.frame.DebuggerFramesList? {
        if (component is com.intellij.xdebugger.impl.frame.DebuggerFramesList) {
            return component
        }
        if (component is java.awt.Container) {
            for (child in component.components) {
                findFramesList(child)?.let { return it }
            }
        }
        return null
    }

    /**
     * Removes the "Evaluate expression / add a watch" row of the Variables
     * panel: a captured state has no process, so there is nothing to evaluate.
     *
     * <p>The row belongs to the watches view of the session (it is created
     * with that panel, not with the tab component), and looking for it in the
     * tab component found nothing. A live debug session keeps its row — this
     * window only.
     */
    private fun hideEvaluateField(session: XDebugSession) {
        val impl = session as? XDebugSessionImpl ?: return
        val tab = runCatching { impl.sessionTab }.getOrNull() ?: return
        // The field is a private component of the watches view: it is not a
        // part of the tree the tab exposes, so a walk over the components
        // never reached it.
        val watches = runCatching { tab.watchesView }.getOrNull()
        // The field is the combo object, not a Swing component: the thing to
        // hide is the component of its editor base.
        val raw = watches?.let { fieldOf(it, "myEvaluateComboBox") }
        val combo = (raw as? com.intellij.xdebugger.impl.ui.XDebuggerEditorBase)?.component
        if (combo != null) {
            hideRow(combo)
        }
    }

    /**
     * Hides the thread chooser above the frames: a captured state has one
     * stack and one thread, and the combo only repeats that over the list.
     */
    private fun hideThreadsChooser(session: XDebugSession) {
        val impl = session as? XDebugSessionImpl ?: return
        val tab = runCatching { impl.sessionTab }.getOrNull() ?: return
        val frames = runCatching { tab.framesView }.getOrNull() ?: return
        val panel = fieldOf(frames, "myThreadsPanel") as? java.awt.Component ?: return
        panel.isVisible = false
        (panel.parent as? java.awt.Container)?.let {
            it.revalidate()
            it.repaint()
        }
    }

    /** A private field of [instance] by name, searched up its class hierarchy. */
    private fun fieldOf(instance: Any, name: String): Any? {
        var type: Class<*>? = instance.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(name)
                field.isAccessible = true
                return field.get(instance)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    /** Hides [combo] and the row it sits alone in. */
    private fun hideRow(combo: java.awt.Component) {
        combo.isVisible = false
        var parent = combo.parent
        while (parent is java.awt.Container && parent.componentCount == 1) {
            parent.isVisible = false
            parent = parent.parent
        }
        (parent as? java.awt.Container)?.revalidate()
        (parent as? java.awt.Component)?.repaint()
    }

    /**
     * The reader closes the tab: the run that produced the state comes to the
     * front. The Debug window keeps its own title.
     */
    private fun watchTabClose(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        if (tabCloseListener != null) {
            return
        }
        val toolWindow = com.intellij.execution.ui.RunContentManager.getInstance(project)
            .getToolWindowByDescriptor(descriptor) ?: return
        val manager = toolWindow.contentManager
        val listener = object : com.intellij.ui.content.ContentManagerListener {
            override fun contentRemoved(event: com.intellij.ui.content.ContentManagerEvent) {
                if (event.content.component === descriptor.component) {
                    manager.removeContentManagerListener(this)
                    tabCloseListener = null
                    goToRunWindow()
                }
            }
        }
        tabCloseListener = listener
        manager.addContentManagerListener(listener)
    }

    /**
     * Selects the frames content of the state window: the stack is what the
     * window is about, no matter which content (the console, on the newer
     * platform) the platform selects by default.
     */
    /** Returns true once the frames content is the selected one. */
    private fun selectFrames(session: XDebugSession): Boolean {
        val descriptor = descriptorOf(session) ?: return false
        val layout = descriptor.runnerLayoutUi
        var manager = layout?.contentManager
        // On the newer platform the layout of the descriptor is a shell: the
        // contents live in the `RunnerContentUi` the layout keeps in a field.
        if (manager == null || manager.contents.isEmpty()) {
            val impl = layout as? com.intellij.execution.ui.layout.impl.RunnerLayoutUiImpl
            val ui = impl?.let {
                runCatching {
                    fieldOf(it, "myContentUI")
                        as? com.intellij.execution.ui.layout.impl.RunnerContentUi
                }.getOrNull()
            }
            manager = ui?.contentManager ?: manager
        }
        if (manager == null) {
            return false
        }
        val frames = manager.contents.firstOrNull { findFramesList(it.component) != null }
            ?: manager.contents.firstOrNull {
                it.component !is com.intellij.execution.ui.ExecutionConsole
            }
            ?: return false
        if (frames.isSelected) {
            return true
        }
        manager.setSelectedContent(frames)
        log.info("state frames content: '${frames.displayName}' selected")
        // Success: the reader owns the tab from here on — no more retries,
        // or an attempt would take the console back from under their click.
        return true
    }

    /**
     * The content of a fresh session builds with a delay: keep selecting the
     * frames and re-titling the tab until both stick, or the attempts run out.
     */
    private fun selectFramesLater(session: XDebugSession, attempt: Int = 0, title: String = "") {
        if (project.isDisposed || attempt > 6) {
            return
        }
        val app = com.intellij.openapi.application.ApplicationManager.getApplication()
        com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
            .schedule({
                app.invokeLater {
                    if (project.isDisposed) {
                        return@invokeLater
                    }
                    val done = runCatching { selectFrames(session) }
                        .onFailure { log.warn("state frames not selected: ${it.message}", it) }
                        .getOrDefault(false)
                    if (title.isNotEmpty()) {
                        runCatching { descriptorOf(session)?.let { renameTab(it, title) } }
                    }
                    if (done && title.isEmpty()) {
                        return@invokeLater
                    }
                    selectFramesLater(session, attempt + 1, title)
                }
            }, 150, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /**
     * Removes "Stop" (and the rerun actions) from the toolbars of the state
     * window: the state is not a process, there is nothing to stop.
     */
    private fun stripRunActionsOfWindow(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        val toolWindow = com.intellij.execution.ui.RunContentManager.getInstance(project)
            .getToolWindowByDescriptor(descriptor)
        stripRunActions(toolWindow?.component ?: descriptor.component)
    }

    private fun stripRunActions(component: java.awt.Component?) {
        if (component is com.intellij.openapi.actionSystem.ActionToolbar) {
            removeRunActions(component.actionGroup)
            component.updateActionsImmediately()
        }
        if (component is java.awt.Container) {
            for (child in component.components) {
                stripRunActions(child)
            }
        }
    }

    private fun removeRunActions(group: com.intellij.openapi.actionSystem.ActionGroup) {
        if (group !is com.intellij.openapi.actionSystem.DefaultActionGroup) {
            return
        }
        val manager = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        for (child in group.childActionsOrStubs.toList()) {
            if (manager.getId(child) in RUN_ACTIONS) {
                group.remove(child)
            } else if (child is com.intellij.openapi.actionSystem.ActionGroup) {
                removeRunActions(child)
            }
        }
    }

    /**
     * Runs the case the window shows under the debugger: a copy of the last
     * LuaUnit run's configuration with this one case, started by the Debug
     * runner (the mobdebug session of a LuaUnit run).
     */
    private fun debugCurrent() {
        val file = currentFile
        val caseName = currentCaseName
        if (file.isEmpty() || caseName.isEmpty()) {
            return
        }
        val runManager = com.intellij.execution.RunManager.getInstance(project)
        val lastName = LuaUnitRunIndex.getInstance(project).lastConfigurationName()
        val configuration = (if (lastName.isNotEmpty()) {
            runManager.findConfigurationByName(lastName)?.configuration
        } else {
            null
        }) as? LuaUnitRunConfiguration
            ?: runManager.allSettings.asSequence()
                .mapNotNull { it.configuration as? LuaUnitRunConfiguration }
                .firstOrNull()
        if (configuration == null) {
            com.intellij.notification.Notifications.Bus.notify(
                com.intellij.notification.Notification(
                    SESSION_NAME,
                    SESSION_NAME,
                    "There is no LuaUnit run configuration to debug this test with",
                    com.intellij.notification.NotificationType.WARNING
                ),
                project
            )
            return
        }
        ensureBreakpointAtFailure()
        // The post-mortem tab of this case is replaced by the live run of the
        // same case: two tabs of one test would only be confusing, and the
        // live one answers every question the dead one can.
        closeWindow()
        val copy = configuration.withFailedCases(
            mapOf(java.nio.file.Path.of(file) to listOf(caseName))
        )
        // The tab of the live run is named after the case it runs: the copy
        // of the run-all configuration kept "All tests", which reads as if the
        // whole suite was about to start.
        copy.name = caseName
        val factory = LuaUnitConfigurationType.getInstance().configurationFactories.first()
        val settings = runManager.createConfiguration(copy, factory)
            .also { it.isTemporary = true }
        com.intellij.execution.ProgramRunnerUtil.executeConfiguration(
            settings,
            com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance()
        )
    }

    /**
     * Puts a line breakpoint on the line the case failed on, unless it is
     * already there: "Debug This Test" is asked for while the failure is in
     * front of the reader, and a run that never stops would only replay it.
     */
    private fun ensureBreakpointAtFailure() {
        val key = keyOf(currentFile, currentCaseName)
        val entry = entryOf(key) ?: return
        val record = LuaUnitRunIndex.getInstance(project).caseByKey(key)
        var file = record?.errorFile.orEmpty()
        var line = record?.errorLine ?: 0
        if (file.isEmpty() || line <= 0) {
            // The state itself knows the innermost frame of the failure.
            val frame = snapshotOf(key, entry)?.frames?.firstOrNull() ?: return
            file = frame.file
            line = frame.line
        }
        if (file.isEmpty() || line <= 0) {
            log.info("debug test: no failure position")
            return
        }
        val virtualFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(file)
        if (virtualFile == null) {
            log.info("debug test: failure file not found: $file")
            return
        }
        val zeroBased = (line - 1).coerceAtLeast(0)
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val existing = manager.allBreakpoints
            .filterIsInstance<com.intellij.xdebugger.breakpoints.XLineBreakpoint<*>>()
            .firstOrNull { it.fileUrl == virtualFile.url && it.line == zeroBased }
        if (existing != null) {
            if (!existing.isEnabled) {
                existing.isEnabled = true
            }
            log.info("debug test: breakpoint already at $file:$line")
            return
        }
        val type = com.intellij.xdebugger.XDebuggerUtil.getInstance()
            .findBreakpointType(com.tang.intellij.lua.debugger.LuaLineBreakpointType::class.java)
        if (type == null) {
            log.info("debug test: no lua line breakpoint type")
            return
        }
        manager.addLineBreakpoint(type, virtualFile.url, zeroBased, null)
        log.info("debug test: breakpoint added at $file:$line")
    }

    /**
     * Closes the state window right away: a new run is about to start, and a
     * tab of a state that is no longer the last fail would only confuse.
     */
    fun closeWindow() {
        autoStopped = false
        val current = session
        val tab = descriptor
        session = null
        descriptor = null
        framesHooked = false
        currentFile = ""
        currentCaseName = ""
        if (current != null) {
            runCatching { current.stop() }
        }
        if (tab != null) {
            closeDescriptor(tab)
        }
    }

    /** Removes the tab of [descriptor] from its run tool window, if it is still there. */
    private fun closeDescriptor(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        if (!com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread) {
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) closeDescriptor(descriptor)
            }
            return
        }
        runCatching {
            com.intellij.execution.ui.RunContentManager.getInstance(project).removeRunContent(
                com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),
                descriptor
            )
        }
        val toolWindow = com.intellij.execution.ui.RunContentManager.getInstance(project)
            .getToolWindowByDescriptor(descriptor) ?: return
        val content = toolWindow.contentManager.contents
            .firstOrNull { it.component === descriptor.component } ?: return
        toolWindow.contentManager.removeContent(content, true)
    }

    /**
     * The session of [process] is gone — "Stop" of the window or a closed tab:
     * the tab goes away with it, and the next click opens a new one.
     */
    private fun forget(process: LuaUnitSnapshotProcess) {
        if (session?.debugProcess === process) {
            session = null
            framesHooked = false
            if (autoStopped) {
                // The tab stays: the state is shown as an already stopped
                // session, and the reader closes it when done.
                autoStopped = false
            } else {
                val tab = descriptor
                descriptor = null
                if (tab != null) {
                    closeDescriptor(tab)
                }
                goToRunWindow()
            }
        }
    }

    /** The window is gone: the run that produced the state comes to the front. */
    private fun goToRunWindow() {
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                return@invokeLater
            }
            val toolWindow = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
                .getToolWindow(
                    com.intellij.execution.executors.DefaultRunExecutor
                        .getRunExecutorInstance().toolWindowId
                ) ?: return@invokeLater
            if (toolWindow.contentManager.contentCount > 0) {
                toolWindow.activate(null)
            }
        }
    }

    private fun closeSession() {
        val current = session ?: return
        session = null
        descriptor = null
        framesHooked = false
        currentFile = ""
        currentCaseName = ""
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            runCatching { current.stop() }
        }
    }

    private fun trim() {
        var total = state.cases.sumOf { it.json.length.toLong() }
        while (total > MAX_BYTES && state.cases.size > 1) {
            val oldest = state.cases.minByOrNull { it.time } ?: break
            state.cases.remove(oldest)
            parsed.remove(keyOf(oldest.file, oldest.caseName))
            total -= oldest.json.length
        }
    }

    private fun keyOf(file: String, caseName: String): String =
        LuaUnitRunIndex.canonical(file) + "\u0000" + caseName

    /**
     * The output of the last LuaUnit run, as the console of its tab holds it.
     * The state window prints the same text into its own console, so the case
     * a failure opens comes with the log that explains it.
     */
    /**
     * The text of the run console itself: the output of the node selected in
     * its tree. A fallback for the case log when the case name does not match.
     */
    fun runConsoleText(): String {
        val console = LuaUnitTestConsole.consoleForProject(project) ?: return ""
        val view = runCatching { console.consoleView }.getOrNull() ?: return ""
        val impl = (view as? com.intellij.execution.testframework.ui.BaseTestsOutputConsoleView)
            ?.console as? com.intellij.execution.impl.ConsoleViewImpl ?: return ""
        val app = com.intellij.openapi.application.ApplicationManager.getApplication()
        return runCatching {
            var text = ""
            val read = Runnable {
                impl.flushDeferredText()
                text = impl.text
            }
            if (app.isDispatchThread) read.run() else app.invokeAndWait(read)
            text
        }.getOrDefault("")
    }

    fun runCaseOutput(): List<Pair<String, Boolean>> {
        val console = LuaUnitTestConsole.consoleForProject(project) ?: return emptyList()
        val chunks = console.caseOutput(currentCaseName)
        log.info("state console: case '${currentCaseName}' ${chunks.sumOf { it.first.length }} chars")
        return chunks
    }

    override fun getState(): State = synchronized(lock) { state }

    override fun loadState(state: State) {
        // The workspace file keeps paths macro-based ($PROJECT_DIR$/tests/x.lua),
        // while the run index keys are absolute: expanding them here is what
        // makes a state found by the click after a restart.
        val macros = com.intellij.openapi.components.PathMacroManager.getInstance(project)
        synchronized(lock) {
            for (entry in state.cases) {
                entry.file = macros.expandPath(entry.file) ?: entry.file
                entry.baseDir = macros.expandPath(entry.baseDir) ?: entry.baseDir
            }
            this.state = state
            parsed.clear()
        }
    }

    override fun dispose() {
        closeSession()
    }

    companion object {
        /** How much of one case's output the state keeps. */
        private const val MAX_OUTPUT_CHARS = 200_000

        private const val SESSION_NAME = "LuaUnit: state at failure"

        /** The name of the frames tab of the state window. */



        /** The run actions a captured state cannot serve. */
        private val RUN_ACTIONS = setOf("Stop", "Rerun", "Restart")

        /** What all the states of a run may take in the workspace file. */
        private const val MAX_BYTES = 32L * 1024 * 1024

        fun getInstance(project: Project): LuaUnitSnapshots = project.service()
    }
}
