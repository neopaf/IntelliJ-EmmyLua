package com.tang.intellij.lua.debugger.luaunit.snapshot

import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunConfiguration
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import com.tang.intellij.lua.debugger.luaunit.snapshot.LuaUnitRestoredRun

/**
 * Brings the tab of the last LuaUnit run back — but only when the user opens
 * the Run (or Debug) tool window, the way they would look for it.
 *
 * <p>The platform does not restore run tabs (the process is gone, IJPL-11716),
 * so the tab is rebuilt from the results the run left in the workspace file
 * (see [LuaUnitRunIndex]) and shown as the configuration's own tab
 * ([LuaUnitRestoredRun]).
 *
 * <p>Nothing appears on its own: a project that is opened and left alone keeps
 * its tool windows closed and no tab is built. A real run of this session wins
 * over the restored one — its tab is already there, and a stale copy next to it
 * would only confuse.
 */
class LuaUnitRunRestoreOpener private constructor(private val project: Project) {

    private val log = Logger.getInstance("LuaUnit")

    /** Set once a tab is shown or a real run is found: the restore happens at most once. */
    private var settled = false

    /** Subscribes the opener to the Run/Debug tool window. Called once per project. */
    fun arm() {
        log.info("restore: armed for ${project.name}")
        project.messageBus.connect(project).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(toolWindow: ToolWindow) {
                    if (isRunToolWindow(toolWindow.id)) {
                        restore()
                    }
                }
            }
        )
        // The layout of the previous session may already have the panel shown:
        // no "shown" event will come for it, so look once, after startup.
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                return@invokeLater
            }
            val manager = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
            val visible = RUN_TOOL_WINDOW_IDS.any { manager.getToolWindow(it)?.isVisible == true }
            if (visible) {
                restore()
            }
        }
    }

    private fun isRunToolWindow(id: String): Boolean = id in RUN_TOOL_WINDOW_IDS

    private fun restore() {
        if (settled || project.isDisposed) {
            return
        }
        val index = LuaUnitRunIndex.getInstance(project)
        if (index.lastRunCases().isEmpty()) {
            return
        }
        val runManager = RunManager.getInstance(project)
        // A tab of this session is already there (a run was started): the
        // user is looking at live content, not at a memory of the last one.
        if (RunContentManager.getInstance(project).allDescriptors.isNotEmpty()) {
            settled = true
            return
        }
        val settings = configurationOf(runManager)
        val configuration = settings?.configuration as? LuaUnitRunConfiguration
        if (configuration == null) {
            log.info("restore: no LuaUnit configuration to restore")
            return
        }
        settled = true
        log.info("restore: showing the tab of '${configuration.name}'")
        LuaUnitRestoredRun.show(project, configuration, DefaultRunExecutor.getRunExecutorInstance())
    }

    /**
     * The configuration of the last run, by the name the index kept; a
     * renamed or removed configuration falls back to the one the plugin
     * creates ("All tests") and then to any LuaUnit configuration.
     */
    private fun configurationOf(runManager: RunManager): com.intellij.execution.RunnerAndConfigurationSettings? {
        val name = LuaUnitRunIndex.getInstance(project).lastConfigurationName()
        if (name.isNotEmpty()) {
            runManager.findConfigurationByName(name)?.let { return it }
        }
        runManager.findConfigurationByName(ALL_TESTS)?.let { return it }
        return runManager.allSettings.firstOrNull {
            it.configuration is LuaUnitRunConfiguration
        }
    }

    companion object {
        private const val RUN_TOOL_WINDOW = "Run"
        private const val DEBUG_TOOL_WINDOW = "Debug"
        private const val ALL_TESTS = "All tests"
        private val RUN_TOOL_WINDOW_IDS = listOf(RUN_TOOL_WINDOW, DEBUG_TOOL_WINDOW)

        fun arm(project: Project) {
            LuaUnitRunRestoreOpener(project).arm()
        }
    }
}
