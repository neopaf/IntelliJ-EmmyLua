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

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem

/**
 * The call-stack steps of a file: which frames stand on which lines and where
 * a click on a frame leads.
 *
 * <p>One reader for the three entries into the same navigation — the gutter
 * arrows, the context actions of the editor and their keys. They must agree on
 * what a line offers, so they ask here.
 *
 * <p>Only the stack of the case the user last opened from the test tree is
 * offered while such a case is known (see [LuaUnitRunIndex.activeCaseKey]):
 * a run with many failures would otherwise paint every stack at once.
 */
internal object LuaUnitCallStack {

    /**
     * The steps drawn on [line] (1-based) of the file at [path]. The line is
     * matched by its recorded text, so an edit above the failure moves the
     * arrow with the line it marks.
     */
    fun linksAt(
        project: Project,
        document: Document,
        path: String,
        line: Int
    ): List<LuaUnitRunIndex.CallLink> {
        val index = LuaUnitRunIndex.getInstance(project)
        // A stack is drawn for the case the user chose: one opened from the
        // run/debug tree, or the only one that failed on the line the caret
        // stands on (the caret selects it — see [LuaUnitCaretSelection]). A
        // line where several cases failed says nothing about which trace is
        // meant, and every stack of the run would paint at once.
        val active = index.activeCaseKey()
            ?: LocalFileSystem.getInstance().findFileByPath(path)
                ?.let { LuaUnitFailureInlayHints.failuresAt(project, it, line).singleOrNull() }
                ?.key()
            ?: return emptyList()
        val links = index.stackLinksIn(path).filter { it.caseKey == active }
        if (links.isEmpty()) {
            return emptyList()
        }
        val text = LuaUnitCaseLines.lineText(document, line)
        val exact = links.filter {
            it.frame.line == line && (it.frame.text.isEmpty() || it.frame.text == text)
        }
        if (exact.isNotEmpty()) {
            return exact
        }
        return links.filter {
            it.frame.text.isNotEmpty() &&
                LuaUnitCaseLines.alignedLine(document, it.frame.line, it.frame.text) == line
        }
    }

    /** The first upward or downward step on [line], if the line offers one. */
    fun linkAt(
        project: Project,
        document: Document,
        path: String,
        line: Int,
        up: Boolean
    ): LuaUnitRunIndex.CallLink? =
        linksAt(project, document, path, line).firstOrNull { it.up == up }

    /** Opens the frame a step leads to. */
    fun navigate(project: Project, link: LuaUnitRunIndex.CallLink) {
        // The step is the user's choice of the case: the run/debug tree
        // selects it, as a click on the case would, and the editor marks the
        // stack of that very case from now on.
        if (LuaUnitRunIndex.getInstance(project).setActiveCaseByKey(link.caseKey)) {
            LuaUnitHighlights.refreshMarks(project, "stack step")
        }
        LuaUnitTestConsole.selectCase(project, link.caseKey)
        val frame = link.target
        val file = LocalFileSystem.getInstance().findFileByPath(frame.file) ?: return
        OpenFileDescriptor(project, file, (frame.line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    /** The tooltip of a step: the frame it opens and where that frame is. */
    fun tooltip(project: Project, link: LuaUnitRunIndex.CallLink): String {
        val frame = link.target
        val name = frame.functionName.ifEmpty { "frame" }
        val direction = if (link.up) "caller" else "callee"
        return "Go to $direction: $name (${shownPath(project, frame.file)}:${frame.line})"
    }

    /** The file of [path] the way the project view shows it. */
    private fun shownPath(project: Project, path: String): String {
        val base = project.basePath ?: return path
        return if (path.startsWith(base)) path.substring(base.length).trimStart('/') else path
    }
}
