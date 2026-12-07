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

package com.tang.intellij.lua.debugger

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.impl.XSourcePositionImpl
import com.intellij.xdebugger.impl.ui.tree.nodes.XValueNodeImpl
import com.tang.intellij.lua.psi.LuaFileUtil
import java.awt.event.MouseEvent

/**
 * The source text of a function value, the way both debuggers send it: the
 * state window's runner and the bundled mobdebug write the same string —
 * `@file.lua:12` for a chunk loaded from a file, `native` for a C function,
 * `=chunk` (or empty) when the chunk names no file.
 *
 * <p>So both stacks read it here, and a value is filled the same way in either
 * window: its text is what a reader wants to see (`file.lua:12`, `native`),
 * the leading `@` of a chunk name is a Lua marker and never reaches the
 * screen, and [file]/[line] are only set when the text names a place a click
 * can open.
 */
class LuaFunctionSource private constructor(
    /** The text of the value: `file.lua:12`, `native`, or the raw chunk name. */
    val text: String,
    /** The file a click opens, or null when [text] names no place. */
    val file: String?,
    /** The definition line (1-based), 0 when [file] is null. */
    val line: Int
) {
    companion object {
        private const val NATIVE = "native"

        /** `debug.getinfo`'s name of a C function: `=[C]` (with the line it
         *  has none of), shown as [NATIVE] instead. */
        private const val C_CHUNK = "=[C]"

        /** Reads the source of a function the way the debuggers send it. */
        fun parse(source: String?): LuaFunctionSource {
            val value = source ?: return LuaFunctionSource("", null, 0)
            if (value == NATIVE || value.startsWith(C_CHUNK)) {
                return LuaFunctionSource(NATIVE, null, 0)
            }
            if (!value.startsWith("@")) {
                // `=chunk` of a loaded string, an empty text: no place to open.
                return LuaFunctionSource(value, null, 0)
            }
            val body = stripCurrentDir(value.substring(1))
            // The line is the last `:number` tail; a Windows path has enough
            // colons of its own, so only the tail is tried, never the middle.
            val colon = body.lastIndexOf(':')
            val line = if (colon > 0) body.substring(colon + 1).toIntOrNull() ?: 0 else 0
            if (line <= 0) {
                return LuaFunctionSource(body, null, 0)
            }
            return LuaFunctionSource(body, body.substring(0, colon), line)
        }

        /** `./tests/x.lua` and `.\tests\x.lua` name the current dir: the name
         *  reads better and resolves the same without the prefix. */
        private fun stripCurrentDir(path: String): String {
            var name = path
            while (name.startsWith("./") || name.startsWith(".\\")) {
                name = name.substring(2)
            }
            return name
        }

        /** The text of the place [file]:[line] the way it is shown: the path
         *  from the root of [project] when the file is inside it (a full path
         *  says nothing a reader needs), the file's own path otherwise. */
        fun display(project: Project?, file: String, line: Int): String {
            val base = project?.basePath
            var path = file
            if (!base.isNullOrEmpty() && path.length > base.length) {
                val rest = path.substring(base.length)
                if (rest.startsWith("/") || rest.startsWith("\\")) {
                    path = rest.substring(1)
                }
            }
            return "$path:$line"
        }
    }
}

/**
 * The link of a value's row that opens the place the value names, and the one
 * place that resolves such a place in both debuggers.
 *
 * <p>The state window and the mobdebug debugger have their own values (a
 * captured state and a live session), but the place they show is resolved the
 * same way and opened the same way, so neither keeps a copy of the other.
 *
 * @param text what the link shows (`file.lua:12`)
 * @param project the project the place is opened in
 * @param positionOf resolves the place; it runs off the EDT, so it may touch
 * the index and refresh the VFS
 */
class LuaSourceLink(
    private val text: String,
    private val project: Project?,
    private val positionOf: (String, Int) -> XSourcePosition?
) {
    /**
     * Adds the link to the row of [node]: the platform draws it in the line,
     * keeps the hand cursor over it and dispatches the click itself, so a
     * plain click opens [file]:[line] — no context menu and no `F4`.
     *
     * @return true when the row took the link (the caller then empties the
     * plain value text, so the link is the visible text and not a copy of it)
     */
    fun addTo(node: XValueNode, file: String, line: Int): Boolean {
        val link = object : XDebuggerTreeNodeHyperlink(text) {
            override fun getLinkTooltip(): String = "Open $file:$line"

            override fun onClick(event: MouseEvent) {
                val app = ApplicationManager.getApplication()
                // The tree clicks on the EDT; a file lookup is not free, and
                // a missing file is even refreshed into the VFS, so the jump
                // is computed off the EDT and navigated back on it.
                app.executeOnPooledThread {
                    val navigable = positionOf(file, line) ?: return@executeOnPooledThread
                    app.invokeLater {
                        val target = project ?: return@invokeLater
                        if (!target.isDisposed) {
                            navigable.createNavigatable(target).navigate(true)
                        }
                    }
                }
            }
        }
        return addHyperlink(node, link)
    }

    companion object {
        private val LOG = Logger.getInstance("LuaUnit")

        /**
         * The position of [line] (1-based, the way Lua reports it) in [path],
         * or null when the IDE does not have the file.
         *
         * <p>A debug source names a file either absolutely (a LuaUnit snapshot
         * does) or relative to the run's working dir (a chunk name of a
         * required module); an absolute one is looked up in the file system and
         * refreshed into the VFS when the IDE has not seen it yet, a relative
         * one is resolved in the index.
         */
        fun positionOf(project: Project?, path: String, line: Int): XSourcePosition? {
            if (project == null || path.isEmpty() || line <= 0) return null
            val file = resolveFile(project, path) ?: return null
            return XSourcePositionImpl.create(file, line - 1)
        }

        /** The file [path] names, for the callers that need the file itself
         *  (a place in it, or the declarations of a line): the one resolution
         *  both debuggers use. */
        internal fun resolveFile(project: Project, path: String): VirtualFile? {
            // An absolute path is a file system lookup, not an index query:
            // resolving it through the file index would be a slow operation
            // on the EDT.
            val absolute = isAbsolutePath(path)
            var file = if (absolute) {
                LocalFileSystem.getInstance().findFileByPath(path)
            } else {
                LuaFileUtil.findFile(project, path)
            }
            if (file == null && absolute) {
                // A snapshot names a file the IDE may not have seen yet: refresh
                // the path instead of reporting a value without a position.
                file = LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
            }
            return file
        }

        /** An absolute path, Unix or Windows: `/x`, `C:\x`, `C:/x`, `\\host\x`.
         *  A relative Windows path (`tests\x.lua`) has backslashes too, so a
         *  backslash alone does not make a path absolute. */
        private fun isAbsolutePath(path: String): Boolean {
            return path.startsWith("/") || path.startsWith("\\") ||
                (path.length > 2 && path[1] == ':' && (path[2] == '\\' || path[2] == '/'))
        }

        /**
         * Adds [link] to the row of [node], when the row can take one.
         *
         * <p>A value node of the tree takes it directly ([XValueNodeImpl]) and
         * the tree draws and dispatches the link itself. The 2026 platform
         * instead builds a row from a presentation bridge: a node that only
         * implements the value node interface and talks to the frontend over
         * RPC (`XValuePresentationBridgeKt$computePresentation$…$valueNode…`).
         * That bridge carries the link through its own
         * `addAdditionalHyperlink`, a method its interface gained after 2025.3:
         * it is called as the node's own method, since the plugin is compiled
         * against the older interface.
         */
        private fun addHyperlink(node: XValueNode, link: XDebuggerTreeNodeHyperlink): Boolean {
            val impl = node as? XValueNodeImpl
            if (impl != null) {
                // the platform keeps one link per row
                if (impl.hasLinks()) return false
                impl.addAdditionalHyperlink(link)
                return true
            }
            val method = node.javaClass.methods.firstOrNull {
                it.name == "addAdditionalHyperlink" && it.parameterCount == 1
            } ?: return false
            return runCatching {
                method.invoke(node, link)
            }.onFailure {
                LOG.info("source link: ${it.javaClass.simpleName}: ${it.message}")
            }.isSuccess
        }
    }
}
