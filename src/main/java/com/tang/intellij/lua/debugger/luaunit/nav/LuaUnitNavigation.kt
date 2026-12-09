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

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

/**
 * Where a click on a case lands.
 *
 * <p>A case has two shapes: a declared case is a `function Suite:test_x()`,
 * and a generated one is a data row named by its `id`/`desc`. A click goes to
 * the case's own name, not to the line start: the first letter of the string
 * literal for a data row, the `test_x` word for a declaration. The offset is
 * taken from the editor's document, so comments, inlay blocks and folded
 * regions above the line do not move it.
 */
object LuaUnitNavigation {

    /** `id =` / `desc =` — the row names the case with the value after it. */
    private val DATA_NAME = Regex("""\b(?:id|desc)\s*=\s*""")

    /** `function Suite:test_x(` — the declaration's own name. */
    private val DECLARED_NAME = Regex("""[:.]\s*([A-Za-z_]\w*)\s*\(""")

    /** A plain global declaration: `function test_x(`. */
    private val GLOBAL_NAME = Regex("""\btest\w*""")

    /** Opens [line] (1-based) of [file] at the case's name. */
    fun open(project: Project, file: Path, line: Int, requestFocus: Boolean) {
        val virtualFile = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return
        open(project, virtualFile, line, requestFocus)
    }

    /** Opens [line] (1-based) of [virtualFile] at the case's name. */
    fun open(project: Project, virtualFile: VirtualFile, line: Int, requestFocus: Boolean) {
        val document = FileDocumentManager.getInstance().getDocument(virtualFile) ?: return
        val index = (line - 1).coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
        val start = document.getLineStartOffset(index)
        val offset = offset(project, virtualFile, line) ?: start
        // OpenFileDescriptor takes a 0-based line and a column, not an offset.
        val column = (offset - start).coerceAtLeast(0)
        val descriptor = OpenFileDescriptor(project, virtualFile, index, column)
        val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
            .openTextEditor(descriptor, requestFocus)
        if (editor == null) {
            descriptor.navigate(requestFocus)
            return
        }
        // The caret and the scroll are set explicitly: a reused editor does
        // not always follow the descriptor, and the click looked like a no-op.
        val offsetToShow = start + column
        fun show() {
            if (project.isDisposed || editor.isDisposed) {
                return
            }
            runCatching {
                editor.caretModel.moveToOffset(offsetToShow)
                val position = editor.offsetToLogicalPosition(offsetToShow)
                editor.scrollingModel.scrollTo(
                    position,
                    com.intellij.openapi.editor.ScrollType.CENTER
                )
                editor.scrollingModel.scrollToCaret(com.intellij.openapi.editor.ScrollType.CENTER)
            }
        }
        show()
        // An editor of a tab that is opening is laid out after this call: the
        // caret and the scroll are set again on the next two ticks.
        val app = com.intellij.openapi.application.ApplicationManager.getApplication()
        app.invokeLater { show() }
        app.invokeLater { show() }
    }

    /**
     * The offset of the case's name on [line] (1-based): the first letter of
     * the row's `id`/`desc` literal, or the `test_x` word of a declaration.
     * Null when the file or the line cannot be read.
     */
    fun offset(project: Project, virtualFile: VirtualFile, line: Int): Int? {
        val document = FileDocumentManager.getInstance().getDocument(virtualFile) ?: return null
        val index = (line - 1).coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
        val start = document.getLineStartOffset(index)
        val end = document.getLineEndOffset(index)
        if (end <= start) {
            return start
        }
        val text = document.charsSequence
        val segment = text.subSequence(start, end)

        DATA_NAME.find(segment)?.let { match ->
            // The value follows the `=`: the name starts after its quote,
            // single or double.
            for (index in match.range.last + 1 until segment.length) {
                if (segment[index] == '\'' || segment[index] == '"') {
                    return start + index + 1
                }
            }
        }
        DECLARED_NAME.find(segment)?.let { match ->
            return start + match.groups[1]!!.range.first
        }
        GLOBAL_NAME.find(segment)?.let { match ->
            return start + match.range.first
        }
        return start
    }
}
