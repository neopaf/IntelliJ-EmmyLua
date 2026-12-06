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
                hideEvaluateField(session)
                hideThreadsChooser(session)
                renameTab(descriptor, snapshot.caseName)
                // The window is about the state only: the empty console the
                // platform adds to every debug tab is removed, so the one
                // content left is the frames and variables view.
                hideConsole(descriptor)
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
                // The platform titles the window with the executor's name on
                // every activation: the state's own title goes last.
                renameFramesContent(descriptor)
                watchTabClose(descriptor)
                stripRunActionsOfWindow(descriptor)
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
                        hideEvaluateField(session)
                        descriptor?.let {
                            renameFramesContent(it)
                            stripRunActionsOfWindow(it)
                        }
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
     * The inner tab of the window says what it shows: a captured state has a
     * stack of frames and the variables of the shown frame, no threads.
     */
    private fun renameFramesContent(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        val layout = descriptor.runnerLayoutUi ?: return
        var found = false
        for (content in layout.contentManager.contents) {
            if (findFramesList(content.component) == null) {
                continue
            }
            found = true
            content.tabName = FRAMES_CONTENT_NAME
            content.displayName = FRAMES_CONTENT_NAME
            // The tab of the grid keeps its own name (the default of the
            // layout, "Threads & Variables"): it is what the tab paints.
            val tab = tabOf(layout, content)
            if (tab == null) {
                continue
            }
            runCatching { layout.defaults.initTabDefaults(tab.defaultIndex, FRAMES_CONTENT_NAME, null) }
            // The tab itself keeps its own text: the name of the grid's
            // default is what paints it until the tab is laid out again.
            runCatching {
                val tabs = (fieldOf(layout, "myContentUI")
                    as? com.intellij.execution.ui.layout.impl.RunnerContentUi)?.tabs
                for (info in tabs?.tabs.orEmpty()) {
                    if (info.`object` === tab) {
                        info.setText(FRAMES_CONTENT_NAME)
                    }
                }
            }

        }
        if (!found) {
            return
        }
    }

    /** The tab of the grid that holds [content]. */
    private fun tabOf(
        layout: com.intellij.execution.ui.RunnerLayoutUi,
        content: com.intellij.ui.content.Content
    ): com.intellij.execution.ui.layout.impl.TabImpl? {
        val ui = layout as? com.intellij.execution.ui.layout.impl.RunnerLayoutUiImpl ?: return null
        return runCatching {
            (fieldOf(ui, "myContentUI") as? com.intellij.execution.ui.layout.impl.RunnerContentUi)
                ?.getStateFor(content)?.tab as? com.intellij.execution.ui.layout.impl.TabImpl
        }.getOrNull()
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

    /** Removes the console content of the debug tab: no process, no log. */
    private fun hideConsole(descriptor: com.intellij.execution.ui.RunContentDescriptor) {
        val layout = descriptor.runnerLayoutUi ?: return
        val content = layout.contentManager.contents.firstOrNull {
            it.component is com.intellij.execution.ui.ConsoleView
        } ?: return
        layout.removeContent(content, true)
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
        private const val SESSION_NAME = "LuaUnit: state at failure"

        /** The name of the frames tab of the state window. */
        private const val FRAMES_CONTENT_NAME = "Stack & Variables"



        /** The run actions a captured state cannot serve. */
        private val RUN_ACTIONS = setOf("Stop", "Rerun", "Restart")

        /** What all the states of a run may take in the workspace file. */
        private const val MAX_BYTES = 32L * 1024 * 1024

        fun getInstance(project: Project): LuaUnitSnapshots = project.service()
    }
}
