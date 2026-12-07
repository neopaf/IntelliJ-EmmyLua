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
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import com.intellij.util.Processor
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.impl.XSourcePositionImpl
import com.tang.intellij.lua.Constants
import com.tang.intellij.lua.psi.LuaClassMember
import com.tang.intellij.lua.psi.LuaDeclarationTree
import com.tang.intellij.lua.psi.search.LuaShortNamesManager
import com.tang.intellij.lua.search.SearchContext

/**
 * The place a variable of a stopped frame is declared at.
 *
 * <p>Both debuggers show the values of a frame next to the code ("values
 * inline") and open the place of a value by `F4`, and the platform asks a
 * value for that place through [com.intellij.xdebugger.frame.XValue.computeSourcePosition].
 * A function names its definition itself; a plain variable does not, so its
 * place is looked up here.
 *
 * <p>A local lives in the file of its frame, above the line the frame stopped
 * at: the declarations of that line are walked up, and the one with the
 * value's name is the answer. A global lives wherever an assignment to it is,
 * in any file of the project: its place is the one "Go To Declaration" of a
 * global name opens (the `_G` member index). The caller knows which kind a
 * value is, so only the matching lookup is made.
 *
 * <p>The mobdebug debugger does the local one for its live values and the
 * state window the matching one for the captured values, so the lookups live
 * here once and neither debugger keeps a copy of the other.
 */
object LuaVariableDeclarations {

    /**
     * The position of the declaration of the local [name] visible from [line]
     * (1-based, the way Lua reports lines) in [file], or null when the name is
     * not declared there or the IDE does not have the file.
     */
    fun localPositionOf(project: Project?, file: String, line: Int, name: String): XSourcePosition? =
        declarationPositionOf(project, file, line, name, local = true)

    /**
     * The position of the global declaration of [name] in [file] itself — an
     * assignment to a name the file does not make local. Empty for a global
     * the file does not declare.
     *
     * <p>No index is read: a "values inline" hint is only drawn in the file of
     * the current frame, so this is the one place a hint of a global can go —
     * and the one lookup that is cheap enough to run while the tree of values
     * is being built.
     */
    fun fileGlobalPositionOf(project: Project?, file: String, line: Int, name: String): XSourcePosition? =
        declarationPositionOf(project, file, line, name, local = false)

    /** A local or a global declaration of [name] in [file] above [line]. */
    private fun declarationPositionOf(
        project: Project?,
        file: String,
        line: Int,
        name: String,
        local: Boolean
    ): XSourcePosition? {
        if (project == null || file.isEmpty() || line <= 0 || name.isEmpty()) {
            return null
        }
        return ApplicationManager.getApplication().runReadAction<XSourcePosition?> {
            val virtualFile = LuaSourceLink.resolveFile(project, file) ?: return@runReadAction null
            // The document, not the file's editor: a value is asked for its
            // place before (or without) the file being opened, and the text
            // of the document is all the lookup needs.
            val document = FileDocumentManager.getInstance().getDocument(virtualFile)
                ?: return@runReadAction null
            if (line > document.lineCount) {
                return@runReadAction null
            }
            val psiFile = PsiManager.getInstance(project).findFile(virtualFile)
                ?: return@runReadAction null
            val element = psiFile.findElementAt(document.getLineStartOffset(line - 1))
                ?: return@runReadAction null
            var found: XSourcePosition? = null
            LuaDeclarationTree.get(psiFile).walkUp(element) {
                if (it.isLocal == local && it.name == name) {
                    found = XSourcePositionImpl.createByElement(it.psi)
                    false
                } else {
                    true
                }
            }
            found
        }
    }

    /**
     * The position of the assignment that declares the global [name], in any
     * file of the project, or null when no file assigns it.
     *
     * <p>The index is the one [com.tang.intellij.lua.psi.resolve] reads for a
     * global name — the assignments of `_G` members — so the place is the one
     * the editor opens from a use of the name.
     *
     * <p>The index may have to be waited for on its first read, and the
     * platform calls this on the EDT (for `F4` only, never while the tree of
     * values is built): the wait is allowed here on purpose — the jump is an
     * explicit action of the reader, and the alternative is no jump at all.
     */
    @Suppress("DEPRECATION")
    fun globalPositionOf(project: Project?, name: String): XSourcePosition? {
        if (project == null || name.isEmpty()) {
            return null
        }
        return com.intellij.util.SlowOperations.allowSlowOperations(
            com.intellij.openapi.util.ThrowableComputable<XSourcePosition?, RuntimeException> {
                ApplicationManager.getApplication().runReadAction<XSourcePosition?> {
                    var found: LuaClassMember? = null
                    LuaShortNamesManager.getInstance(project).processMembers(
                        className = Constants.WORD_G,
                        fieldName = name,
                        context = SearchContext.get(project),
                        processor = Processor { member ->
                            found = member
                            false
                        }
                    )
                    found?.let { XSourcePositionImpl.createByElement(it) }
                }
            }
        )
    }
}
