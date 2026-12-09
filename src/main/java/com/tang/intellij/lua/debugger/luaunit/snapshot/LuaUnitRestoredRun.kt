package com.tang.intellij.lua.debugger.luaunit.snapshot

import com.intellij.execution.Executor
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerRegistry
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitConsoleProperties
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitNode
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitSuite
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestConsole
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitDebugFailedAction
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitDiscovery
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitExecutionResult
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunConfiguration
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import com.tang.intellij.lua.debugger.luaunit.snapshot.LuaUnitShowStateAction
import java.io.OutputStream

/**
 * The tab of the last LuaUnit run, brought back after a restart.
 *
 * <p>The platform does not restore run tabs: the tab of a finished run is a
 * process and a model in memory, and both are gone (IJPL-11716 is still open).
 * A LuaUnit run, however, leaves its results in the workspace file (see
 * [LuaUnitRunIndex]), and the tree can be built from the discovery alone — so
 * the tab is rebuilt with the stored results and shown the way the real run
 * was shown.
 *
 * <p>Nothing is started here. The console is attached to an already terminated
 * process handler, which is what makes the platform create the tests tree and
 * close it; the results are then replayed into the nodes.
 */
internal object LuaUnitRestoredRun {

    private val LOG = Logger.getInstance("LuaUnit")

    /**
     * Builds the tab of [configuration] with the results of the last run and
     * shows it. Returns null when there is nothing to restore: no records, no
     * discovered tree, no suites of the stored files.
     */
    fun show(
        project: Project,
        configuration: LuaUnitRunConfiguration,
        executor: Executor
    ): RunContentDescriptor? {
        val stored = LuaUnitRunIndex.getInstance(project).lastRunCases()
        if (stored.isEmpty()) {
            return null
        }
        val tree = try {
            LuaUnitDiscovery(configuration).discover()
        } catch (e: Exception) {
            // A manifest that is gone or broken is not a reason to report an
            // error at startup: the run tab is simply not restored.
            LOG.info("restore: discovery failed: ${e.message}")
            return null
        }
        val suites = restoredSuites(configuration, tree, stored)
        if (suites.isEmpty()) {
            LOG.info("restore: no suites of the last run")
            return null
        }
        // The console properties carry the executor: the toolbar and the
        // "rerun" actions of the restored tab behave the way the Run tab does.
        val console = LuaUnitTestConsole(
            configuration,
            LuaUnitConsoleProperties(configuration, executor),
            false,
            tree,
            suites
        )
        val view = console.createView()
        val handler = RestoredRunProcessHandler()
        // The platform builds the tree when it is attached to a process and the
        // process starts; this one has no process at all and is terminated as
        // soon as the results are in place.
        view.attachToProcess(handler)
        handler.startNotify()
        console.restore(stored)
        handler.finish()

        val result = LuaUnitExecutionResult(
            view, handler,
            arrayOf(
                // The same toolbar, in the same order, as a live run: the
                // state of a case stays reachable after a restart.
                console.rerunFailedAction(),
                LuaUnitDebugFailedAction(configuration, console),
                LuaUnitShowStateAction(console)
            )
        )
        val runManager = RunManager.getInstance(project)
        val settings = runManager.findConfigurationByName(configuration.name)
            ?: runManager.allSettings.firstOrNull { it.configuration === configuration }
            ?: return null
        val runner = RunnerRegistry.getInstance().getRunner(executor.id, configuration)
            ?: return null
        val environment = ExecutionEnvironment(executor, runner, settings, project)
        // RunContentBuilder only builds the descriptor (its layout, toolbar and
        // actions); showing it is the caller's job — that is what the platform
        // does after a real runner returns.
        val descriptor = RunContentBuilder(result, environment).showRunContent(null)
        val manager = RunContentManager.getInstance(project)
        if (descriptor != null) {
            manager.showRunContent(executor, descriptor)
        }
        LOG.info("restore[${project.name}]: descriptor=${descriptor != null} tabs=${manager.allDescriptors.size}")
        if (descriptor == null || manager.allDescriptors.isEmpty()) {
            // Last resort: register the console itself. It has no runner
            // toolbar, but a tab is better than nothing.
            val fallback = RunContentDescriptor(view, handler, view.component, configuration.name).also {
                it.setActivateToolWindowWhenAdded(false)
                it.isAutoFocusContent = false
            }
            manager.showRunContent(executor, fallback)
            LOG.info("restore[${project.name}]: fallback tabs=${manager.allDescriptors.size}")
            return fallback
        }
        return descriptor
    }

    /**
     * The suites of the discovered tree reduced to the cases of the last run:
     * a run of one file or one case must show exactly what it ran, not the
     * whole manifest.
     */
    private fun restoredSuites(
        configuration: LuaUnitRunConfiguration,
        tree: LuaUnitNode.Root,
        stored: Collection<LuaUnitRunIndex.CaseResult>
    ): List<LuaUnitSuite> {
        val byFile = HashMap<String, MutableSet<String>>()
        for (case in stored) {
            byFile.getOrPut(LuaUnitRunIndex.canonical(case.testFile)) { HashSet() }.add(case.caseName)
        }
        val suites = ArrayList<LuaUnitSuite>()
        for (suite in LuaUnitTestConsole.suitesOf(configuration, tree)) {
            val key = LuaUnitRunIndex.canonical(suite.file.toAbsolutePath().normalize().toString())
            val names = byFile[key] ?: continue
            // An ignored case never runs, so the index has no record of it:
            // it is part of the tree all the same, the way a live run shows it.
            val cases = suite.cases.filter {
                it.ignored || it.name in names || it.displayName in names
            }
            if (cases.isEmpty()) {
                continue
            }
            suites.add(LuaUnitSuite(suite.section, suite.file, suite.displayName, cases, null))
        }
        return suites
    }

    /**
     * The process handler of a tab that has no process: it starts, is
     * immediately terminated, and the stop button does nothing.
     */
    private class RestoredRunProcessHandler : ProcessHandler() {
        override fun destroyProcessImpl() {}
        override fun detachProcessImpl() {}
        override fun detachIsDefault(): Boolean = false
        override fun getProcessInput(): OutputStream? = null

        /** The tab has no process: it ends as soon as its results are in place. */
        fun finish() {
            notifyProcessTerminated(0)
        }
    }
}
