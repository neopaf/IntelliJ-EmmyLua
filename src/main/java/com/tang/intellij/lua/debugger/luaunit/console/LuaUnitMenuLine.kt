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

package com.tang.intellij.lua.debugger.luaunit.console

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.Editor
import java.awt.IllegalComponentStateException
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities

/**
 * The line (1-based) an editor action is about.
 *
 * <p>A context menu is opened on the line under the mouse, while the caret may
 * stand anywhere: a right click does not always move it, and the PSI element
 * the menu carries is the whole statement, which starts on another line than
 * the one the user clicked (a table's `{`, a `local` a few lines above).
 *
 * <p>The event of the menu itself is not the click that opened it: the mouse
 * event of a chosen item belongs to the popup, and its point means nothing to
 * the editor. The line of the right click that built the menu is remembered
 * and used for the item then; a key or the main menu answers by the caret.
 */
internal object LuaUnitMenuLine {

    /** The editor and the line of the last menu built over it. */
    @Volatile
    private var menuEditor: Editor? = null

    @Volatile
    private var menuLine: Int = 0

    fun of(event: AnActionEvent, editor: Editor): Int {
        val under = lineUnderMouse(event, editor)
        if (under > 0) {
            menuEditor = editor
            menuLine = under
            return under
        }
        if (isMenuEvent(event)) {
            val remembered = menuLine
            if (remembered > 0 && menuEditor === editor) {
                return remembered
            }
        }
        return editor.document.getLineNumber(editor.caretModel.offset) + 1
    }

    /**
     * True when the event comes from a popup (a chosen menu item), not from the
     * editor the menu was built for.
     */
    private fun isMenuEvent(event: AnActionEvent): Boolean {
        val mouse = event.inputEvent as? MouseEvent ?: return false
        val content = menuEditor?.contentComponent ?: return true
        val source = mouse.component ?: return true
        return !SwingUtilities.isDescendingFrom(source, content)
    }

    /** The line of the right click, or 0 when the event is not a mouse one. */
    private fun lineUnderMouse(event: AnActionEvent, editor: Editor): Int {
        val mouse = event.inputEvent as? MouseEvent ?: return 0
        if (mouse.id != MouseEvent.MOUSE_CLICKED &&
            mouse.id != MouseEvent.MOUSE_PRESSED &&
            mouse.id != MouseEvent.MOUSE_RELEASED
        ) {
            return 0
        }
        val content = editor.contentComponent ?: return 0
        val source = mouse.component
        // A popup's own mouse event is not a click into the editor.
        if (source != null && source !== content && !SwingUtilities.isDescendingFrom(source, content)) {
            return 0
        }
        val point = if (source != null && source !== content) {
            try {
                SwingUtilities.convertPoint(source, mouse.point, content)
            } catch (e: IllegalComponentStateException) {
                return 0
            }
        } else {
            mouse.point
        }
        val position = editor.xyToLogicalPosition(point)
        if (position.line < 0 || position.line >= editor.document.lineCount) {
            return 0
        }
        return position.line + 1
    }
}
