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
        var time: Long = 0L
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
                it.time = System.currentTimeMillis()
            })
            trim()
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
            descriptor = started.runContentDescriptor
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
            val descriptor = descriptorOf(session)
            if (descriptor != null) {
                hookFramesList(descriptor)
                renameTab(descriptor, snapshot.caseName)
                // The window is about the state only: the empty console the
                // platform adds to every debug tab is removed, so the one
                // content left is the frames and variables view.
                hideConsole(descriptor)
            }
            val stack = LuaExecutionStack(LuaUnitSnapshotFrames.of(project, snapshot, fallbackName))
            session.positionReached(LuaSuspendContext(stack))
            session.showExecutionPoint()
            // A reused window may be behind another tab or hidden: the click
            // brings it to the front, as a click on the case of a live
            // debugger does.
            if (descriptor != null) {
                com.intellij.execution.ui.RunContentManager.getInstance(project).toFrontRunContent(
                    com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),
                    descriptor
                )
            }
            // The tab of a session that has just been created is laid out
            // later in the same EDT queue: the view is selected once more on
            // the next tick, when its content exists.
            val impl = session as? XDebugSessionImpl
            if (impl != null) {
                com.intellij.xdebugger.impl.ui.XDebugSessionTab.showFramesView(impl)
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        com.intellij.xdebugger.impl.ui.XDebugSessionTab.showFramesView(impl)
                    }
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
        return descriptor?.takeIf { candidate -> all.any { it === candidate } }
            ?: session.runContentDescriptor
            ?: all.firstOrNull { it.displayName == session.sessionName }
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
        log.info("snapshot frames list: ${list?.javaClass?.name ?: "not found"}")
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

    /** Removes the console content of the debug tab: no process, no log. */
    private fun hideConsole(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        val layout = descriptor.runnerLayoutUi ?: return
        val content = layout.contentManager.contents.firstOrNull {
            it.component is com.intellij.execution.ui.ConsoleView
        } ?: return
        layout.removeContent(content, true)
    }

    /** The session of [process] is gone: the next click opens a new one. */
    private fun forget(process: LuaUnitSnapshotProcess) {
        if (session?.debugProcess === process) {
            session = null
            descriptor = null
            framesHooked = false
        }
    }

    private fun closeSession() {
        val current = session ?: return
        session = null
        descriptor = null
        framesHooked = false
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

    override fun getState(): State = synchronized(lock) { state }

    override fun loadState(state: State) {
        // The workspace file keeps paths macro-based ($PROJECT_DIR$/tests/x.lua),
        // while the run index keys are absolute: expanding them here is what
        // makes a state found by the click after a restart.
        val macros = com.intellij.openapi.components.PathMacroManager.getInstance(project)
        synchronized(lock) {
            for (entry in state.cases) {
                entry.file = macros.expandPath(entry.file)
                entry.baseDir = macros.expandPath(entry.baseDir)
            }
            this.state = state
            parsed.clear()
        }
    }

    override fun dispose() {
        closeSession()
    }

    companion object {
        private const val SESSION_NAME = "LuaUnit: state at failure"

        /** What all the states of a run may take in the workspace file. */
        private const val MAX_BYTES = 8L * 1024 * 1024

        fun getInstance(project: Project): LuaUnitSnapshots = project.service()
    }
}
