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

import com.intellij.openapi.editor.Editor
import java.awt.FontMetrics

/**
 * The vertical anchor every LuaUnit hint draws its text at: the baseline of the
 * line the hint belongs to.
 *
 * <p>The baseline must be the one the platform uses for the code itself.
 * `(height - metrics.height) / 2 + metrics.ascent` was that value while the
 * editor's line was exactly the font's height; 2026.2 keeps a leading the font
 * metrics do not show, and a hint computing its own baseline sits a couple of
 * pixels above the code. The editor knows the line's ascent, so the hints take
 * it from there — one place, so a hint, a status line and a fixtures block
 * cannot drift apart again.
 */
internal object LuaUnitInlayText {

    /**
     * The baseline of a line: the editor's own ascent — the value it draws its
     * text at, whatever leading the platform keeps.
     */
    fun baseline(editor: Editor): Int = editor.ascent

    /**
     * The baseline inside a box the hint sizes itself: the text is centred in
     * the box, with the line's ascent when the caller knows it (a hint that is
     * drawn inline on a line), the font's ascent otherwise (a box of its own,
     * a block element's inner row).
     */
    fun baseline(metrics: FontMetrics, boxHeight: Int, ascent: Int = 0): Int =
        if (ascent > 0) ascent else (boxHeight - metrics.height) / 2 + metrics.ascent
}
