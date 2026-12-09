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

package com.tang.intellij.lua.debugger.luaunit.nav

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitHighlights
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import java.awt.Color

/**
 * Colours a test file or a fixture in the project view by what the last run
 * said about it: green when everything that touched the file passed, red when
 * something failed.
 *
 * <p>This is the standard "problem file" decoration of the tree: the name is
 * tinted, the icon and the rest of the row stay as they are. A file no run
 * knows keeps the regular colour.
 *
 * <p>The name of a node with uncommitted changes belongs to the VCS, though:
 * the tree has already put the change colour of `FileStatusManager` on it, and
 * a tint of ours would hide the fact that the file needs a commit. Such a node
 * keeps its VCS colour and shows no result of a run.
 */
class LuaUnitProjectViewDecorator : ProjectViewNodeDecorator {

    override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
        val file = node.virtualFile ?: return
        if (LuaUnitHighlights.isRunning()) {
            return
        }
        if (hasVcsColour(node.project, file)) {
            return
        }
        val index = LuaUnitRunIndex.getInstance(node.project)
        val status = (if (file.isDirectory) {
            index.aggregateUnder(file.path)
        } else {
            index.aggregateOf(file.path)
        }) ?: return
        data.forcedTextForeground =
            if (status == LuaUnitRunIndex.Status.FAILED) FAILED_COLOR else PASSED_COLOR
    }

    /**
     * Whether the tree colours the node by its VCS status: it reads
     * `FileStatusManager` the same way — a directory by its recursive status, a
     * file by its own, and falls back to the own status when the recursive one
     * has no colour — and takes the colour of that status. A status with no
     * colour leaves the name alone. The statuses of a path the VCS does not
     * track (unknown, ignored) do not count: their grey says nothing about a
     * commit.
     */
    private fun hasVcsColour(project: Project, file: VirtualFile): Boolean {
        val manager = FileStatusManager.getInstance(project)
        val status = if (file.isDirectory) {
            manager.getRecursiveStatus(file).takeIf { it.color != null } ?: manager.getStatus(file)
        } else {
            manager.getStatus(file)
        }
        if (status == FileStatus.UNKNOWN || status == FileStatus.IGNORED) {
            return false
        }
        return status.color != null
    }

    companion object {
        /** The tree's own test colours, tuned for both themes. */
        private val PASSED_COLOR: Color = JBColor(0x59A869, 0x499C54)
        private val FAILED_COLOR: Color = JBColor(0xDB5860, 0xC7222D)
    }
}
