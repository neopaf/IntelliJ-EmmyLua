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

package com.tang.intellij.lua.debugger.luaunit.editor.inlay

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.util.ui.JBFont
import java.awt.Font
import java.awt.FontMetrics

/**
 * The look every LuaUnit hint is drawn with: the baseline of the line it
 * belongs to and the font of an inlay hint.
 *
 * <p>The font is the platform's own rule for inlay hints, not the editor's
 * font as is: one point smaller than the editor font (never below one), in
 * the family the setting "Use editor font for inlay hints" picks — the
 * editor's own when it is on, the UI label font otherwise — and in the
 * style the color scheme gives its "Inline hints" (a scheme that draws them
 * italic draws the LuaUnit ones italic too). A hint that invents its own
 * size stands out next to the platform's hints the same editor shows.
 *
 * <p>A settings change must show the same minute it is made, the way the
 * platform's own hints do it: renderers keep what [font] returned and call
 * it again before every paint, comparing the instances — the same object
 * while nothing changed, a new one the moment a setting did.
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
     * text at, whatever leading the platform keeps. A hint drawn inline on a
     * line sits at it; a block element, whose rows are its own, centres its
     * text in a row instead.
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

    /**
     * The font of a hint: one point smaller than the editor font, of the
     * family "Use editor font for inlay hints" picks, in the style the scheme
     * draws inline hints in — the value the platform's own hints are drawn
     * with, so both kinds read as one.
     *
     * <p>The same instance comes back while every setting stands — renderers
     * compare it to see whether their metrics have grown stale; a new one the
     * moment the editor font, its family, the inlay option or the UI font
     * changed.
     */
    fun font(editor: Editor): Font {
        val scheme = editor.colorsScheme
        val size = maxOf(1f, scheme.editorFontSize2D - 1f)
        val style = scheme.getAttributes(DefaultLanguageHighlighterColors.INLAY_DEFAULT)?.fontType
            ?: Font.PLAIN
        val editorFont = EditorSettingsExternalizable.getInstance().isUseEditorFontInInlays
        val base = if (editorFont) EditorUtil.getEditorFont() else JBFont.label()
        val cached = cache[editor]
        if (cached != null && cached.size == size && cached.style == style &&
            cached.editorFont == editorFont && cached.family == base.family &&
            cached.baseSize == base.size
        ) {
            return cached.font
        }
        val font = base.deriveFont(style, size)
        cache[editor] = Cached(size, style, editorFont, base.family, base.size, font)
        // A note of what a hint's font is made of: the size next to the
        // editor's own shows at a glance whether the rule is followed.
        com.intellij.openapi.diagnostic.Logger.getInstance("LuaUnit").info(
            "hint font: editor size=${scheme.editorFontSize2D}, " +
                "useEditorFont=$editorFont, base=${base.family} ${base.size}, " +
                "hint=style $style, size $size (${font.size2D})"
        )
        return font
    }

    /** The metrics of [font], measured the way the editor component measures. */
    fun metrics(editor: Editor): FontMetrics =
        editor.contentComponent.getFontMetrics(font(editor))

    /** One entry of the font cache: what the font was derived from. */
    private class Cached(
        val size: Float,
        val style: Int,
        val editorFont: Boolean,
        val family: String?,
        val baseSize: Int,
        val font: Font
    )

    /**
     * The fonts of the live editors. A hint asks for its font before every
     * paint, and the decision is a handful of settings reads; the entry dies
     * with its editor.
     */
    private val cache = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Editor, Cached>()
    )
}
