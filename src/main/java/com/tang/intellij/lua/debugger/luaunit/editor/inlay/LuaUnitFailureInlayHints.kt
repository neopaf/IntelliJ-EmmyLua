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

import com.intellij.codeInsight.hints.FactoryInlayHintsCollector
import com.intellij.codeInsight.hints.ImmediateConfigurable
import com.intellij.codeInsight.hints.InlayHintsCollector
import com.intellij.codeInsight.hints.InlayHintsProvider
import com.intellij.codeInsight.hints.InlayHintsSink
import com.intellij.codeInsight.hints.InlayPresentationFactory
import com.intellij.codeInsight.hints.NoSettings
import com.intellij.codeInsight.hints.SettingsKey
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitCaretSelection
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitCaseLines
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitDataRows
import com.tang.intellij.lua.debugger.luaunit.editor.fixture.indentPixelWidth
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitErrorColors
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitFailureText
import com.tang.intellij.lua.debugger.luaunit.editor.inlay.LuaUnitInlayText
import com.tang.intellij.lua.debugger.luaunit.editor.marker.LuaUnitStatusIcons
import com.tang.intellij.lua.debugger.luaunit.nav.LuaUnitNavigation
import com.tang.intellij.lua.debugger.luaunit.protocol.LuaUnitFixtureMatch
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The place a case failed at, with the assertion's own text right after it.
 *
 * <p>For a plain test the failure sits on its assertion line. A generated case
 * is different: its assertion is a line of the generator every row shares, so
 * the failure is shown at the row of the data module (`id = "..."`) instead —
 * and, when the assertion names the field it compared (`Test failed: NAME:
 * out_id`), at that very field of the row.
 *
 * <p>A short message is shortened; a click opens the expected/actual diff of
 * the assertion (expected on the left, actual on the right), or the whole
 * message when the failure had no two values.
 */
class LuaUnitFailureInlayHints : InlayHintsProvider<NoSettings> {

    override fun getCollectorFor(
        file: PsiFile,
        editor: Editor,
        settings: NoSettings,
        sink: InlayHintsSink
    ): InlayHintsCollector {
        val virtualFile = file.virtualFile ?: return EmptyCollector()
        // The cases of a run still going are shown as they finish: the run
        // publishes its results in portions, and waiting for the last one is
        // what made a long run silent.
        val index = LuaUnitRunIndex.getInstance(file.project)
        val path = LuaUnitRunIndex.canonical(virtualFile.path)
        if (!index.hasResultsFor(path)) {
            return EmptyCollector()
        }
        watchIndent(editor)
        return Collector(file.project, editor, index, path)
    }

    override fun createSettings(): NoSettings = NoSettings()

    /** The documents whose indentation is watched, once each. */
    private val watchedIndents = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<com.intellij.openapi.editor.Document, Boolean>())
    )

    /**
     * A top hint starts in the column its code starts in, and that column is
     * read when the hint is built. Editing the indentation of the declaration
     * has to rebuild the hint, or it keeps the old column: the editor's hint
     * pass is told about every change of a line's leading blanks.
     */
    private fun watchIndent(editor: Editor) {
        val document = editor.document
        val project = editor.project ?: return
        synchronized(watchedIndents) {
            if (!watchedIndents.add(document)) {
                return
            }
        }
        document.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
            override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) {
                if (isIndentChange(document, event)) {
                    // The pass itself is restarted: marking it for the next
                    // pass is not enough, a whitespace change schedules no pass
                    // of its own, and the hint keeps its old column forever.
                    com.intellij.codeInsight.daemon.impl.InlayHintsPassFactoryInternal.Companion
                        .restartDaemonUpdatingHints(project)
                }
            }
        })
    }

    /** True when [event] only touched the leading blanks of its line. */
    private fun isIndentChange(
        document: com.intellij.openapi.editor.Document,
        event: com.intellij.openapi.editor.event.DocumentEvent
    ): Boolean {
        val offset = event.offset
        if (offset < 0 || offset > document.textLength) {
            return false
        }
        val line = document.getLineNumber(offset)
        val start = document.getLineStartOffset(line)
        var firstCode = start
        val end = document.getLineEndOffset(line)
        while (firstCode < end && document.charsSequence[firstCode].isWhitespace()) {
            firstCode++
        }
        if (offset > firstCode) {
            return false
        }
        val fragment = event.newFragment
        for (index in 0 until fragment.length) {
            if (!fragment[index].isWhitespace()) {
                return false
            }
        }
        return true
    }

    override val name: String = "LuaUnit failures"

    override val key: SettingsKey<NoSettings> = KEY

    override val previewText: String = "❌ Expected 200, got 403"

    override val isVisibleInSettings: Boolean = false

    override fun createConfigurable(settings: NoSettings): ImmediateConfigurable =
        object : ImmediateConfigurable {
            override fun createComponent(listener: com.intellij.codeInsight.hints.ChangeListener): JComponent =
                JPanel()
        }

    /** Nothing to show: the file has no failures of the last run. */
    private class EmptyCollector : InlayHintsCollector {
        override fun collect(element: PsiElement, editor: Editor, sink: InlayHintsSink): Boolean = true
    }

    /** One hint: the line to mark, what to say and the record behind it. */
    class Site(
        val line: Int,
        val text: String,
        val failure: LuaUnitRunIndex.CaseResult,
        /** The other failures of the same line, behind `(+n errors)`. */
        val others: List<LuaUnitRunIndex.CaseResult> = emptyList()
    )

    /**
     * One pass over the file: the platform calls [collect] for every element,
     * and the hints are built and added on the first call only.
     */
    private class Collector(
        private val project: Project,
        editor: Editor,
        private val index: LuaUnitRunIndex,
        private val path: String
    ) : FactoryInlayHintsCollector(editor) {

        private var collected = false

        override fun collect(element: PsiElement, editor: Editor, sink: InlayHintsSink): Boolean {
            if (collected) {
                return true
            }
            collected = true
            val document = editor.document
            val computed = sites(element.containingFile, document.lineCount)
            for (site in computed) {
                val line = site.line - 1
                if (line < 0 || line >= document.lineCount) {
                    continue
                }
                val offset = insertionOffset(element.containingFile, document, site.line)
                // One presentation for the whole hint. Three elements at one
                // offset are laid out by the platform on its own terms (the
                // last one may hide the others), and the gap, the icon and
                // the text must read as one mark anyway.
                //
                // Only a failed assertion is a link: it opens the platform's
                // list of the line's tests, so it is drawn in the scheme's link
                // colour and underlined. An `error()` has no diff to open: its
                // text is plain bright red, with no underline and no hand
                // cursor to promise a click.
                val diff = site.failure.expected != null && site.failure.actual != null
                val values = LuaUnitFailureText.values(site.failure)
                // Every failure of the line, this one included: the count is
                // in the suffix at the end of the hint, for a comparison and an
                // error() alike.
                val count = site.others.size + 1
                // The case the reader came to from the run/debug tree: its own
                // short name says which test the hint is about, the count of
                // the line says nothing to that reader.
                val activeKey = index.activeCaseKey()
                val activeName = if (activeKey != null && site.failure.key() == activeKey) {
                    shortNameOf(site.failure)
                } else {
                    null
                }
                // One text for every failure of the line says what broke; two
                // different ones say nothing at all — the hint then hides them
                // and points to the list of the line's tests instead.
                // A case chosen in the run/debug tree is the one the reader
                // looks at: its own text is shown even when the other failures
                // of the line say something else.
                val mixed = count > 1 && activeName == null &&
                    (listOf(site.failure) + site.others)
                        .map { LuaUnitFailureText.text(it) }
                        .distinct()
                        .size > 1
                val shownValues = if (mixed) null else values
                val label = when {
                    mixed -> "Click here/tree to select test ($count)"
                    values == null -> site.text
                    else -> ""
                }
                val shownCount = if (mixed) 1 else count
                // A line with a single failure belongs to that one test: its
                // own name says which case broke, and putting the caret on the
                // line selects that case in the tests tree (see
                // [LuaUnitCaretSelection]).
                val shownName = when {
                    mixed -> null
                    activeName != null -> activeName
                    count == 1 -> shortNameOf(site.failure)
                    else -> null
                }
                // A long line leaves no room for the hint after the code: it
                // goes above the line instead of running off the screen. The
                // hint above starts in the column its line starts in (the same
                // spaces and tabs the fixtures block of a declaration uses).
                // A declaration line (`function`, `desc`, `id = ...`) already
                // carries the fixtures block above it: a top hint there would
                // land on top of it, so such a line always keeps the hint
                // inline, however long it is.
                // How much room the hint itself takes: the line is "long"
                // only when the code and the hint together do not fit the
                // visible area, not merely because the line is wide.
                //
                // The width is measured without the name of the chosen case:
                // that name appears a moment after the file opens (the choice
                // is made when the platform asks for the failure's place), and
                // a hint that moves to the top as the name arrives is a blink.
                // Without the name the decision is the same on both passes.
                // The name of a line's only failure is always shown, so it is
                // measured as well: nothing changes when the line is selected.
                val widthName = if (count == 1) shownName else null
                val hintWidth = hintWidthOf(editor, site, label, shownValues, shownCount, widthName)
                val top = site.line != site.failure.declarationLine &&
                    isLongLine(editor, document, site.line, hintWidth)
                // The hint above starts in the column its line starts in (the
                // same blanks, a tab expanded the way the editor does it): the
                // presentation asks the editor for that room when it draws, on
                // the thread that can answer — an estimate taken here lands a
                // couple of pixels to the right of the code.
                val indentLine = if (top) site.line else 0
                val presentation = FailurePresentation(
                    iconOf(site.failure),
                    // The hint sits on the editor's own baseline, so it is
                    // drawn in the hints' own font — one point smaller than the
                    // code, of the family the platform's setting picks; the
                    // presentation takes the font itself every time it draws,
                    // so a settings change shows itself at once.
                    editor,
                    // An inline hint is given the whole height of the line and
                    // must centre itself in it, not in its own smaller box.
                    if (top) 0 else editor.lineHeight,
                    if (top) 0 else LuaUnitInlayText.baseline(editor),
                    // The hint above a line starts in the line's own column;
                    // the presentation measures that column when it draws.
                    indentLine,
                    // The air between the code and a hint on its right; a
                    // hint above a line starts in the line's own column and
                    // needs none.
                    if (top) "" else "  ",
                    label,
                    // Only a comparison underlines the difference it shows: an
                    // error() stays plain red, and only the count is a link.
                    if (mixed) false else diff,
                    // An error() leads to the test: its text is underlined
                    // like any other link.
                    if (mixed) true else values == null,
                    shownValues,
                    shownCount,
                    shownName,
                    // The suffix leads to the tests only when the hint is not
                    // already on the declaration: there, the hint is where the
                    // tests are.
                    !mixed && site.line != site.failure.declarationLine,
                    // A mixed line's text is a link of the scheme's own colour.
                    mixed
                )
                val shown = factory.mouseHandling(
                    presentation,
                    object : InlayPresentationFactory.ClickListener {
                        override fun onClick(event: MouseEvent, translated: Point) {
                            // The suffix (the count or the case's name) is the
                            // way to the line's tests; the text of a comparison
                            // is its diff — one opens at once, several ask
                            // which one. Both lists are the plugin's own, and
                            // both open at the pointer, where the click was.
                            val inSuffix = presentation.suffixClickable &&
                                translated.x >= presentation.suffixStart
                            val failures = listOf(site.failure) + site.others
                            if (!inSuffix && diff) {
                                LuaUnitFailureInlayHints.showDiff(project, failures, atMouse = true)
                            } else {
                                LuaUnitFailureInlayHints.showTests(project, failures, atMouse = true)
                            }
                        }
                    },
                    null
                )
                if (top) {
                    sink.addBlockElement(offset, true, true, 0, shown)
                } else {
                    sink.addInlineElement(offset, true, shown, false)
                }
            }
            return true
        }

        /**
         * How much width the hint of [site] takes, roughly: the two spaces of
         * air, the icon, the text (the shared and own parts of a comparison's
         * values in the hint's own font, the actual one bold) and its suffix —
         * the short name of the case or the count of the line.
         */
        private fun hintWidthOf(
            editor: Editor,
            site: Site,
            label: String,
            values: LuaUnitFailureText.Values?,
            count: Int,
            activeName: String?
        ): Int {
            // The hint's own font, the one it is drawn in: measuring the text
            // with the editor's larger one would send lines above needlessly.
            val font = LuaUnitInlayText.font(editor)
            val plain = java.awt.Canvas().getFontMetrics(font)
            val bold = java.awt.Canvas().getFontMetrics(
                font.deriveFont(font.style or java.awt.Font.BOLD)
            )
            val body = if (values == null) {
                plain.stringWidth(label)
            } else {
                // The pieces of a value sit flush: the ink of one run is
                // narrower than the sum of its metrics, but the hint is only
                // measured to decide where it goes, and the plain widths are
                // the safe side.
                plain.stringWidth(values.common) +
                    plain.stringWidth(values.expected) +
                    bold.stringWidth(values.actual)
            }
            val suffix = if (activeName != null) {
                plain.stringWidth(" ($activeName)")
            } else if (count > 1) {
                plain.stringWidth(" ($count tests)")
            } else {
                0
            }
            // The icon of the status and the gaps around it.
            return plain.stringWidth("  ") + 20 + body + suffix
        }

        /**
         * True when the code of [line] (1-based) and the hint after it do not
         * fit the visible area together: the hint then goes above the line
         * instead of running off the screen. The right margin is only a
         * fallback for an editor that does not report its visible area.
         */
        private fun isLongLine(
            editor: Editor,
            document: com.intellij.openapi.editor.Document,
            line: Int,
            hintWidth: Int
        ): Boolean {
            if (line < 1 || line > document.lineCount) {
                return false
            }
            val text = document.getText(
                com.intellij.openapi.util.TextRange(
                    document.getLineStartOffset(line - 1),
                    document.getLineEndOffset(line - 1)
                )
            )
            val metrics = java.awt.Canvas().getFontMetrics(
                editor.colorsScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN)
            )
            // The editor's own width in pixels: the scrolling model answers
            // only on the EDT, and the hints are collected off it.
            val margin = editor.settings.getRightMargin(project)
            if (margin > 0) {
                val charWidth = metrics.charWidth('W').coerceAtLeast(1)
                return metrics.stringWidth(text) + hintWidth + 8 > margin * charWidth
            }
            return text.length > 80
        }

        /**
         * The failures of this file. A plain case is marked on its assertion;
         * a generated one on the data row it came from (or on the field the
         * assertion names). Two cases of a loop share one assertion, so a plain
         * line is marked only when exactly one case failed there.
         */
        private fun sites(file: PsiFile, lineCount: Int): List<Site> {
            val cases = index.casesDeclaredIn(path)
            val sites = ArrayList<Site>()
            val shared = ArrayList<Site>()

            val document = PsiDocumentManager.getInstance(project).getDocument(file)
                ?: return emptyList()
            for (case in cases) {
                if (!case.failed) {
                    continue
                }
                // A data case belongs to its row: the field the assertion
                // named, or the row's `id` line. The body of its generator is
                // shared by every row, so the assertion line there says nothing
                // about this very case.
                val line = LuaUnitFailureInlayHints.failureLine(file, document, case)
                if (line < 1) {
                    continue
                }
                if (case.fileLevel) {
                    // The file's own failure: the hint goes to the first line,
                    // to the right of whatever it holds.
                    sites.add(Site(line, textFor(case), case))
                    continue
                }
                if (line != case.declarationLine) {
                    // The assertion is a line of its own: the text sits there.
                    // The same line may serve several cases of a loop, so it is
                    // marked only when exactly one case shares it.
                    shared.add(Site(line, textFor(case), case))
                } else {
                    // Nothing better than the declaration: the text goes to
                    // the right of it, before a comment if the line has one.
                    sites.add(Site(line, textFor(case), case))
                }
            }
            // The assertion of a case declared in another file: a helper of the
            // suite (the data comparison lives in test_common.lua). The tree's
            // double-click opens this very line, so the hint sits here, not on
            // the declaration back in the suite.
            for (failure in index.failuresIn(path)) {
                if (failure.declarationFile == path) {
                    continue
                }
                if (failure.errorLine < 1 || failure.errorLine > lineCount) {
                    continue
                }
                // The line is remembered by its number: an edit above moves it,
                // and a rewritten (or deleted) assertion is no place for a hint
                // any more.
                val line = LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText)
                if (line < 1) {
                    continue
                }
                sites.add(Site(line, textFor(failure), failure))
            }
            // A line shared by several cases (a loop over a table, or two
            // generators) says nothing about one case: it is left alone.
            for (group in shared.groupBy { it.line }.values) {
                if (group.size == 1) {
                    sites.add(group.first())
                }
            }
            // One hint per line: the first failure says what broke, the rest
            // are collected for the popup behind `(+n errors)` — a stack of
            // messages on one line is unreadable.
            val lines = LinkedHashMap<Int, Site>()
            for (site in sites) {
                val known = lines[site.line]
                if (known == null) {
                    lines[site.line] = site
                } else {
                    val others = known.others + site.failure + site.others
                    lines[site.line] = Site(known.line, known.text, known.failure, others)
                }
            }
            // The case the reader came to from the run/debug tree is the one
            // the hint shows first: its values are what the user has just
            // clicked. The other failures of the line stay behind the count.
            val active = index.activeCaseKey()
            if (active != null) {
                for ((line, site) in lines) {
                    if (site.failure.key() == active) {
                        continue
                    }
                    val all = listOf(site.failure) + site.others
                    val first = all.firstOrNull { it.key() == active } ?: continue
                    lines[line] = Site(
                        site.line,
                        textFor(first),
                        first,
                        all.filter { it !== first }
                    )
                }
            }
            return lines.values.filter { it.line in 1..lineCount }
        }

        /**
         * Where the hint goes on its line: right after the code, before the
         * `--` comment when the line has one (a hint after the comment would
         * read as part of it).
         *
         * <p>The comment is a token of the Lua grammar (`SHORT_COMMENT`), not
         * a [com.intellij.psi.PsiComment] instance: only a leaf walk finds it,
         * which is why the hint used to land at the end of the line.
         */
        private fun insertionOffset(
            file: PsiFile,
            document: com.intellij.openapi.editor.Document,
            line: Int
        ): Int {
            val start = document.getLineStartOffset(line - 1)
            val end = document.getLineEndOffset(line - 1)
            var offset = start
            while (offset < end) {
                val leaf = file.findElementAt(offset) ?: break
                if (leaf.node.elementType in COMMENTS) {
                    return maxOf(start, leaf.textRange.startOffset)
                }
                val next = leaf.textRange.endOffset
                offset = if (next > offset) next else offset + 1
            }
            return end
        }

        /** The icon of the test tree: a failed assertion or an error. */
        private fun iconOf(failure: LuaUnitRunIndex.CaseResult): javax.swing.Icon =
            LuaUnitStatusIcons.resultIcon(failure.comparison)

        /** The short name of a case: its own part without the suite. */
        private fun shortNameOf(failure: LuaUnitRunIndex.CaseResult): String {
            val name = failure.displayName.ifEmpty { failure.caseName }
            return name.substringAfterLast('.')
        }

        /** `Expected 200, got 403`, shortened when the message is long. */
        private fun textFor(failure: LuaUnitRunIndex.CaseResult): String =
            LuaUnitFailureText.text(failure)

        /** The diff of the assertion, or the whole message when there is no pair. */
        /**
         * The diff of the hint: the same call the context menu makes, so a
         * click and "View assertEquals Difference" open one and the same
         * dialog (or one and the same list, when the failures differ).
         */
        private fun openDetails(site: Site) {
            showDiff(project, listOf(site.failure) + site.others)
        }

        /**
         * The tests behind the hint: one goes to its declaration at once,
         * several ask which one (the same list the hint's suffix opens).
         */
        private fun openTests(site: Site) {
            showTests(project, listOf(site.failure) + site.others)
        }

        /**
         * Opens the declaration of [failure] — the `function`, `desc` or `id`
         * line the tree's double-click goes to, even when it lives in another
         * file than the assertion.
         */
        private fun openDeclaration(failure: LuaUnitRunIndex.CaseResult) {
            LuaUnitFailureInlayHints.openDeclaration(project, failure)
        }

        /**
         * One line of the popup: the expected value, the icon of the test tree
         * as the separator, the actual value bold and in the palette's error
         * colour (the same look the editor hint has), and the file and the case
         * in grey on the right.
         */
        /** The project-relative name of the file a failure belongs to. */
        private fun fileNameOf(failure: LuaUnitRunIndex.CaseResult): String {
            val path = failure.errorFile.ifEmpty { failure.declarationFile }
                .ifEmpty { failure.testFile }
            val base = project.basePath
            if (base != null && path.startsWith(base)) {
                return path.substring(base.length).trimStart('/')
            }
            return path.substringAfterLast('/')
        }

        /**
         * The diff of one failure: the very same call the context menu makes,
         * so a click on the hint and "View assertEquals Difference" open one
         * dialog, not two look-alikes.
         */
        private fun openDetails(failure: LuaUnitRunIndex.CaseResult) {
            showFailureDetails(project, failure)
        }
    }

    /**
     * One failure hint: the air in front of it (two spaces on its line, none
     * above one), the icon of the test tree and the text. A failed comparison
     * draws its two values around the icon (`expected [icon] actual`), an
     * `error()` its message; a line of several failures ends with `(N
     * tests)`. A comparison is a link to its diff, an `error()` to its test.
     *
     * <p>The two values of a comparison usually share a key (`"id": 1` against
     * `"id": 2`): what they say the same is drawn dimmed, in the comment
     * colour, and only the difference keeps the look of the value — the
     * expected in the link colour, the actual bold and red.
     */
    private class FailurePresentation(
        private val icon: javax.swing.Icon,
        private val editor: Editor,
        private val rowHeight: Int = 0,
        /**
         * The line's own baseline, taken from the editor: the platform draws
         * the text of the line at it, and a hint that computes its own from
         * the font metrics sits a couple of pixels above in 2026.2, where the
         * line keeps a leading the metrics do not know about.
         */
        private val lineBaseline: Int = 0,
        /**
         * The line (1-based) the hint sits above, so it starts in the column
         * the line's own code starts in; 0 for a hint drawn on a line, which
         * needs no room in front.
         */
        private val indentLine: Int = 0,
        private val prefix: String = "  ",
        private val label: String,
        private val link: Boolean,
        private val labelLink: Boolean = false,
        private val values: LuaUnitFailureText.Values? = null,
        private val count: Int = 1,
        /**
         * The short name of the case the reader came to from the run/debug
         * tree: the hint then ends with it instead of the count of the line.
         */
        private val testName: String? = null,
        val suffixClickable: Boolean = false,
        /** True when the label itself is a link of the scheme's link colour. */
        private val labelLinkColor: Boolean = false
    ) : com.intellij.codeInsight.hints.presentation.BasePresentation() {

        /** What one piece of a value is: the shared part, or one side's own. */
        private enum class Role { COMMON, EXPECTED, ACTUAL }

        /** One drawn piece of the hint, with its role. */
        private class Segment(val text: String, val role: Role)

        /**
         * The hint laid out as one run of segments: the shared key in the
         * comment colour, then the difference of each side — the expected in
         * the link colour, the actual bold and red — with the icon between
         * them.
         */
        private val segments: List<Segment> = if (values == null) {
            emptyList()
        } else {
            listOf(
                Segment(values.common, Role.COMMON),
                Segment(values.expected, Role.EXPECTED),
                Segment(values.actual, Role.ACTUAL)
            ).filter { it.text.isNotEmpty() }
        }

        /** How many segments sit left of the icon. */
        private val leftCount: Int = if (values == null) 0 else
            listOf(values.common, values.expected).count { it.isNotEmpty() }

        private var font: java.awt.Font = LuaUnitInlayText.font(editor)
        private var boldFont: java.awt.Font = font.deriveFont(font.style or java.awt.Font.BOLD)
        private var metrics: java.awt.FontMetrics = java.awt.Canvas().getFontMetrics(font)
        private var boldMetrics: java.awt.FontMetrics = java.awt.Canvas().getFontMetrics(boldFont)

        /**
         * Takes the fonts of the moment: the same instance while nothing
         * changed, a rebuild the moment a setting did. Returns true when the
         * drawn text has to be measured again.
         */
        private fun sync(): Boolean {
            val current = LuaUnitInlayText.font(editor)
            if (current === font) {
                return false
            }
            font = current
            boldFont = font.deriveFont(font.style or java.awt.Font.BOLD)
            metrics = java.awt.Canvas().getFontMetrics(font)
            boldMetrics = java.awt.Canvas().getFontMetrics(boldFont)
            inkCache.clear()
            return true
        }

        /** Some icons ask for the component they paint into. */
        private val component = JPanel()
        private val inkCache = HashMap<String, java.awt.Rectangle>()

        private val prefixColor: java.awt.Color
            get() = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
                .globalScheme
                .getAttributes(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.LINE_COMMENT)
                ?.foregroundColor
                ?: com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
                    .globalScheme.defaultForeground

        private val textColor: java.awt.Color
            get() = if (link) LuaUnitErrorColors.link else LuaUnitErrorColors.text

        private fun colorOf(role: Role): java.awt.Color = when (role) {
            Role.COMMON -> prefixColor
            Role.EXPECTED -> textColor
            Role.ACTUAL -> LuaUnitErrorColors.text
        }

        /**
         * The room the hint leaves in front of itself: the blanks its line
         * starts with, in the editor's own pixels (see [indentPixelWidth]).
         * Asked every time the hint is measured or drawn — that is when the
         * editor can answer, and the answer is the one the code below is drawn
         * at.
         */
        private val indent: Int
            get() = if (indentLine > 0) indentPixelWidth(editor, indentLine) else 0

        private fun fontOf(role: Role): java.awt.Font =
            if (role == Role.ACTUAL) boldFont else font

        private val prefixWidth: Int get() = metrics.stringWidth(prefix)
        private val iconWidth: Int get() = icon.iconWidth
        private val iconHeight: Int get() = icon.iconHeight
        private val labelWidth: Int get() = metrics.stringWidth(label)

        private fun inkOf(text: String, textFont: java.awt.Font): java.awt.Rectangle {
            if (text.isEmpty()) {
                return java.awt.Rectangle(0, 0, 0, 0)
            }
            val key = (if (textFont.isBold) "b:" else "p:") + text
            return inkCache.getOrPut(key) {
                java.awt.font.TextLayout(
                    text, textFont, java.awt.font.FontRenderContext(null, true, true)
                ).getPixelBounds(null, 0f, 0f)
            }
        }

        /**
         * The width of one segment, by the advance of its font: the pieces sit
         * flush, so a blank at the end of one — the blank after the `:` of a
         * key — must take its room, and the ink of a run drops it.
         */
        private fun segmentWidth(segment: Segment): Int =
            metricsOf(fontOf(segment.role)).stringWidth(segment.text)

        /** The metrics of one of the two fonts the segments are drawn in. */
        private fun metricsOf(textFont: java.awt.Font): java.awt.FontMetrics =
            if (textFont.isBold) boldMetrics else metrics

        private val valuesWidth: Int
            get() = segments.sumOf { segmentWidth(it) }

        private val suffix: String
            get() = when {
                testName != null -> " ($testName)"
                count > 1 -> " ($count tests)"
                else -> ""
            }

        private val suffixWidth: Int get() = metrics.stringWidth(suffix)

        val suffixStart: Int get() = width - suffixWidth

        override val width: Int
            get() {
                sync()
                return indent + if (segments.isNotEmpty()) {
                    prefixWidth + valuesWidth + 2 + iconWidth + 2 + suffixWidth
                } else {
                    prefixWidth + iconWidth + 2 + labelWidth + suffixWidth
                }
            }

        private val boxHeight: Int get() = maxOf(rowHeight, maxOf(metrics.height, iconHeight))

        override val height: Int
            get() {
                sync()
                return boxHeight
            }

        override fun paint(
            g: java.awt.Graphics2D,
            attributes: com.intellij.openapi.editor.markup.TextAttributes
        ) {
            // A settings change shows itself the same minute: the text below
            // is drawn with the fonts of the moment, not the ones the hint was
            // born with.
            sync()
            val oldColor = g.color
            val oldFont = g.font
            val baseline = LuaUnitInlayText.baseline(metrics, boxHeight, lineBaseline)
            g.color = prefixColor
            g.font = font
            g.drawString(prefix, indent, baseline)
            if (segments.isNotEmpty()) {
                var x = indent + prefixWidth
                for ((index, segment) in segments.withIndex()) {
                    if (index == leftCount) {
                        drawIcon(g, x)
                        x += iconWidth + 2
                    }
                    drawSegment(g, segment, x, baseline)
                    x += segmentWidth(segment)
                }
                drawSuffix(g, x, baseline, textColor, true)
                g.color = oldColor
                g.font = oldFont
            } else {
                val textX = indent + prefixWidth + iconWidth + 2
                val labelInk = inkOf(label, font)
                val labelColor = if (labelLinkColor) LuaUnitErrorColors.link else LuaUnitErrorColors.text
                g.font = font
                g.color = labelColor
                g.drawString(label, textX, baseline)
                val end = textX + labelInk.x + labelInk.width
                drawSuffix(g, end, baseline, labelColor, false)
                if (labelLink) {
                    g.color = labelColor
                    g.drawLine(textX + labelInk.x, baseline + 1, end + suffixWidth, baseline + 1)
                }
                g.color = oldColor
                g.font = oldFont
                drawIcon(g, indent + prefixWidth)
            }
        }

        /** The icon of the test tree, in the place its values leave for it. */
        private fun drawIcon(g: java.awt.Graphics2D, x: Int) {
            val oldComposite = g.composite
            val oldClip = g.clip
            icon.paintIcon(component, g, x, (boxHeight - iconHeight) / 2)
            g.composite = oldComposite
            g.clip = oldClip
        }

        /**
         * One piece of a value: the shared part dimmed and plain, the actual
         * of a comparison bold, and only the own part of each side underlined
         * — the shared part is not what the link is about.
         */
        private fun drawSegment(g: java.awt.Graphics2D, segment: Segment, x: Int, baseline: Int) {
            val textFont = fontOf(segment.role)
            val width = segmentWidth(segment)
            g.font = textFont
            g.color = colorOf(segment.role)
            g.drawString(segment.text, x, baseline)
            if (link && segment.role != Role.COMMON && width > 1) {
                g.drawLine(x, baseline + 1, x + width - 1, baseline + 1)
            }
        }

        private fun drawSuffix(
            g: java.awt.Graphics2D,
            x: Int,
            baseline: Int,
            color: java.awt.Color,
            underline: Boolean
        ) {
            if (suffix.isEmpty()) {
                return
            }
            g.font = font
            g.color = color
            g.drawString(suffix, x, baseline)
            if (underline) {
                val ink = inkOf(suffix, font)
                g.drawLine(x + ink.x, baseline + 1, x + ink.x + ink.width - 1, baseline + 1)
            }
        }

        override fun toString(): String =
            prefix + if (segments.isNotEmpty()) values!!.joined else label + suffix
    }

    companion object {

        private val KEY: SettingsKey<NoSettings> = SettingsKey("luaunit.failures")

        /** The test tree's icon of the failure: a comparison or an error. */
        fun failureIcon(failure: LuaUnitRunIndex.CaseResult): javax.swing.Icon =
            LuaUnitStatusIcons.resultIcon(failure.comparison)

        /** The project-relative name of the file a failure belongs to. */
        internal fun failureFileName(
            project: Project,
            failure: LuaUnitRunIndex.CaseResult
        ): String {
            val path = failure.errorFile.ifEmpty { failure.declarationFile }
                .ifEmpty { failure.testFile }
            val base = project.basePath
            if (base != null && path.startsWith(base)) {
                return path.substring(base.length).trimStart('/')
            }
            return path.substringAfterLast('/')
        }

        /** The diff of a failure: the fixture file on the left when it is known. */
        internal fun showFailureDetails(project: Project, failure: LuaUnitRunIndex.CaseResult) {
            val expected = failure.expected
            val actual = failure.actual
            if (expected != null && actual != null) {
                val factory = DiffContentFactory.getInstance()
                val fixture = fixtureOf(failure.fixturePath)
                val right = LuaUnitFixtureMatch.renderLike(failure.fixturePath, actual) ?: actual
                if (fixture != null) {
                    DiffManager.getInstance().showDiff(
                        project,
                        SimpleDiffRequest(
                            failure.displayName,
                            factory.create(project, fixture),
                            factory.create(right),
                            "Expected (${failure.fixturePath})",
                            "Actual"
                        )
                    )
                } else {
                    DiffManager.getInstance().showDiff(
                        project,
                        SimpleDiffRequest(
                            failure.displayName,
                            factory.create(expected),
                            factory.create(right),
                            "Expected",
                            "Actual"
                        )
                    )
                }
            } else if (failure.message.isNotBlank()) {
                JBPopupFactory.getInstance().createMessage(failure.message)
                    .let { popup -> showPopup(project, popup) }
            }
        }

        /** The fixture file of a matched comparison, when it still exists. */
        internal fun fixtureOf(path: String?): com.intellij.openapi.vfs.VirtualFile? {
            if (path.isNullOrBlank()) {
                return null
            }
            val file = java.io.File(path)
            if (!file.isFile) {
                return null
            }
            return com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                .refreshAndFindFileByIoFile(file)
                ?.takeIf { it.isValid }
        }

        /** The case the user came to from the test tree, when it is one of [failures]. */
        private fun chosenCase(
            project: Project,
            failures: List<LuaUnitRunIndex.CaseResult>
        ): LuaUnitRunIndex.CaseResult? {
            val active = LuaUnitRunIndex.getInstance(project).activeCaseKey() ?: return null
            return failures.firstOrNull { it.key() == active }
        }

        /**
         * The diff of the failures of one line.
         *
         * <p>The case the reader came to from the run/debug tree is shown alone:
         * the question would ask what the user has just chosen. A file opened in
         * any other way asks which diff to show when more than one test failed
         * there with different values — one line of a loop, a data row of two
         * generators. The same pair of values on every failure is one diff.
         */
        fun showDiff(
            project: Project,
            failures: List<LuaUnitRunIndex.CaseResult>,
            atMouse: Boolean = false
        ) {
            if (failures.isEmpty()) {
                return
            }
            val chosen = chosenCase(project, failures)
            if (chosen != null) {
                showFailureDetails(project, chosen)
                return
            }
            if (failures.size == 1) {
                showFailureDetails(project, failures.first())
                return
            }
            // The same pair of values is one diff: there is nothing to ask.
            val first = failures.first()
            val same = first.expected != null && first.actual != null && failures.all {
                it.expected == first.expected &&
                    it.actual == first.actual &&
                    it.fixturePath == first.fixturePath
            }
            if (same) {
                showFailureDetails(project, first)
                return
            }
            JBPopupFactory.getInstance()
                .createPopupChooserBuilder(failures)
                .setTitle("Select test to show diff (${failures.size})")
                .setRenderer(FailureCellRenderer(project))
                .setNamerForFiltering(com.intellij.util.Function { failure ->
                    "${LuaUnitFailureText.text(failure)} " +
                        "${failureFileName(project, failure)} ${failure.displayName}"
                })
                .setItemChosenCallback { showFailureDetails(project, it) }
                .createPopup()
                .let { popup -> showPopup(project, popup, atMouse) }
        }

        /**
         * Shows [popup] over the editor. A popup shown "in focus center" is
         * placed by the focused window, which may belong to another project:
         * closing it then brings that project forward. Anchored to the editor
         * of this project, the popup comes and goes where the user works.
         *
         * <p>A click on a hint opens its list at the pointer: the reader's hand
         * is already there, and a list thrown into the middle of the screen
         * makes the eye and the mouse travel.
         */
        private fun showPopup(
            project: Project,
            popup: com.intellij.openapi.ui.popup.JBPopup,
            atMouse: Boolean = false
        ) {
            if (atMouse) {
                val pointer = java.awt.MouseInfo.getPointerInfo()?.location
                if (pointer != null) {
                    popup.show(com.intellij.ui.awt.RelativePoint(pointer))
                    return
                }
            }
            val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                .selectedTextEditor
            if (editor != null) {
                popup.showInCenterOf(editor.contentComponent)
            } else {
                popup.showInFocusCenter()
            }
        }

        /**
         * The tests of the failures of one line: one goes to its declaration at
         * once, several ask which one. This is the entry of `Cmd+B` (Go to
         * Declaration) and of the hint's suffix: the test itself is what the
         * user asks for here, not the place it failed at.
         */
        fun showTests(
            project: Project,
            failures: List<LuaUnitRunIndex.CaseResult>,
            atMouse: Boolean = false
        ) {
            if (failures.isEmpty()) {
                return
            }
            // The case chosen in the run/debug tree is not asked about: the
            // click goes to its declaration, as a line with one test does.
            val chosen = chosenCase(project, failures)
            if (chosen != null) {
                openDeclaration(project, chosen)
                return
            }
            if (failures.size == 1) {
                openDeclaration(project, failures.first())
                return
            }
            JBPopupFactory.getInstance()
                .createPopupChooserBuilder(failures)
                .setTitle("Select test to go to (${failures.size})")
                .setRenderer(FailureCellRenderer(project))
                .setNamerForFiltering(com.intellij.util.Function { failure ->
                    "${LuaUnitFailureText.text(failure)} " +
                        "${failureFileName(project, failure)} ${failure.displayName}"
                })
                .setItemChosenCallback { openDeclaration(project, it) }
                .createPopup()
                .let { popup -> showPopup(project, popup, atMouse) }
        }

        /**
         * Opens the declaration of [failure] — the `function`, `desc` or `id`
         * line the tree's double-click goes to, even when it lives in another
         * file than the assertion itself.
         */
        fun openDeclaration(project: Project, failure: LuaUnitRunIndex.CaseResult) {
            navigateTo(project, failure.declarationFile, failure.declarationLine)
        }

        /** Opens [line] (1-based) of the file at [path]. */
        private fun navigateTo(project: Project, path: String, line: Int) {
            if (path.isEmpty() || line < 1) {
                return
            }
            val file = java.io.File(path)
            if (!file.isFile) {
                return
            }
            val virtualFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                .refreshAndFindFileByIoFile(file)
                ?.takeIf { it.isValid } ?: return
            LuaUnitNavigation.open(project, virtualFile, line, true)
        }

        /**
         * The same for a file given by its [VirtualFile]: the hints
         * ask for the line's only failure without walking the PSI themselves.
         */
        fun failuresAt(
            project: Project,
            file: com.intellij.openapi.vfs.VirtualFile,
            line: Int
        ): List<LuaUnitRunIndex.CaseResult> {
            val psi = com.intellij.psi.PsiManager.getInstance(project).findFile(file)
                ?: return emptyList()
            return failuresAt(project, psi, line)
        }

        /**
         * The failures the editor marks on [line] (1-based) of [file]: the
         * same ones the hint of that line stands for. An empty list means the
         * line has nothing to do with a test run.
         */
        fun failuresAt(
            project: Project,
            file: PsiFile,
            line: Int
        ): List<LuaUnitRunIndex.CaseResult> {
            val virtualFile = file.virtualFile ?: return emptyList()
            val document = com.intellij.psi.PsiDocumentManager.getInstance(project)
                .getDocument(file) ?: return emptyList()
            val path = LuaUnitRunIndex.canonical(virtualFile.path)
            // The answer is always taken from the run index, never from a cache
            // of the built hints: a rerun PUBLISHES new record objects instead
            // of mutating the old ones, so a cached record keeps saying "failed"
            // after the case has passed. The line is computed with the very
            // functions the hint uses, so the keys work exactly where a hint is
            // shown and nowhere else.
            val index = LuaUnitRunIndex.getInstance(project)
            val result = ArrayList<LuaUnitRunIndex.CaseResult>()
            for (case in index.casesDeclaredIn(path)) {
                if (!case.failed) {
                    continue
                }
                if (failureLine(file, document, case) == line) {
                    result.add(case)
                }
            }
            // An assertion of a helper that lives in this file: the case is
            // declared elsewhere, the throw is here. The line is taken the way
            // the hint takes it — aligned by the recorded TEXT, not by the bare
            // number: a rewritten assertion keeps its number and loses its
            // hint, and the keys must lose it too.
            for (failure in index.failuresIn(path)) {
                if (failure.declarationFile == path) {
                    continue
                }
                if (failure.errorLine < 1) {
                    continue
                }
                if (LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText) == line) {
                    result.add(failure)
                }
            }
            return result
        }

        /**
         * The line the editor marks for a failure: the field the assertion
         * named, the `id` row of a generated case, the assertion of a plain
         * one, and the declaration when nothing better exists. The inlay and
         * the red band of the line ask the same question, so they ask here.
         */
        fun failureLine(
            file: PsiFile,
            document: com.intellij.openapi.editor.Document,
            failure: LuaUnitRunIndex.CaseResult
        ): Int {
            // A failure of the file itself (a load error, a plain script that
            // threw) has no declaration to point at: the traceback names the
            // line that threw, and the mark goes there. Without a trace the
            // first line of the file is the place it belongs to.
            if (failure.fileLevel) {
                if (failure.errorFile == failure.declarationFile &&
                    failure.errorLine in 2..document.lineCount
                ) {
                    val line = LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText)
                    if (line > 0) {
                        return line
                    }
                }
                return if (document.lineCount >= 1) 1 else 0
            }
            if (failure.declarationLine < 1 || failure.declarationLine > document.lineCount) {
                return 0
            }
            // The file may have changed since the run: a record whose line no
            // longer declares the case is stale, and a hint of it would land
            // in the body of another case.
            if (!LuaUnitCaseLines.declares(document, failure.declarationLine, failure)) {
                return 0
            }
            if (isDataRow(file, document, failure)) {
                // The assertion may name the field it compared (`Test failed:
                // NAME: out_id`): then the mark belongs to that field of the
                // row. An `error()` belongs to the line that threw it (a hint
                // in another file is added there, see [sites]). A comparison
                // that named no field belongs to the row's own header — the
                // same place a double-click opens.
                val attribute = LuaUnitDataRows.namedFieldLine(
                    file, document, failure.declarationLine, failure.message
                )
                if (attribute > 0) {
                    return attribute
                }
                // The assertion named no field (or there is no data row): the
                // mark stays where the assertion broke, here or in the helper
                // that holds it — the case's own header is one click away, with
                // its fixtures, and the failing line is what matters.
                if (failure.errorFile.isNotEmpty() && failure.errorFile != failure.declarationFile) {
                    return 0
                }
                if (failure.errorFile == failure.declarationFile && failure.errorLine > 0 &&
                    failure.errorLine <= document.lineCount
                ) {
                    val aligned = LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText)
                    if (aligned > 0) {
                        return aligned
                    }
                }
                // The assertion is gone (rewritten, deleted): no hint. The
                // header is not a fallback any more — the suffix leads there.
                return 0
            }
            // A comparison of a plain case: its place is the assertion that
            // broke, even when the assertion lives in a helper of the suite —
            // the tree's double-click and the hint stand in the same place.
            // A generated case keeps its row (see above): the assertion there
            // is a line every row shares.
            if (failure.comparison) {
                if (failure.errorFile == failure.declarationFile &&
                    failure.errorLine > 0 &&
                    failure.errorLine <= document.lineCount
                ) {
                    val aligned = LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText)
                    if (aligned > 0) {
                        return aligned
                    }
                }
                // The assertion is in another file: the hint lives there.
                return 0
            }
            // An `error()` is marked where the code threw: the hint and the
            // double-click go there (a hint in this file only when the throw
            // is here).
            if (failure.errorFile.isNotEmpty() && failure.errorFile != failure.declarationFile) {
                return 0
            }
            return if (
                failure.errorFile == failure.declarationFile &&
                failure.errorLine > 0 &&
                failure.errorLine != failure.declarationLine &&
                failure.errorLine <= document.lineCount
            ) {
                LuaUnitCaseLines.alignedLine(document, failure.errorLine, failure.errorText)
            } else {
                failure.declarationLine
            }
        }

        /** True when the case is declared by an `id` row of a data module. */
        fun isDataRow(
            file: PsiFile,
            document: com.intellij.openapi.editor.Document,
            failure: LuaUnitRunIndex.CaseResult
        ): Boolean =
            failure.declarationLine in 1..document.lineCount &&
                LuaUnitDataRows.idField(file, document, failure.declarationLine) != null

        /** The leaves the Lua grammar marks a comment with. */
        private val COMMENTS = com.intellij.psi.tree.TokenSet.create(
            com.tang.intellij.lua.psi.LuaTypes.SHORT_COMMENT,
            com.tang.intellij.lua.psi.LuaTypes.BLOCK_COMMENT,
            com.tang.intellij.lua.psi.LuaTypes.DOC_COMMENT
        )
    /** The folder of the case's declaration, the way the data block's list shows it. */
    private fun folderOf(project: Project, failure: LuaUnitRunIndex.CaseResult): String {
        val path = failure.declarationFile.ifEmpty { failure.testFile }
        val base = project.basePath
        val shown = if (base != null && path.startsWith(base)) {
            path.substring(base.length).trimStart('/')
        } else {
            path
        }
        return shown.substringBeforeLast('/', "")
    }

    }


    /**
     * One line of the "select test to show diff" list: the compared values
     * around the icon of the test tree, drawn the way the editor hint draws
     * them — what both values share is dimmed, the icon separates the expected
     * value from the actual one (the expected in the link colour, the actual
     * bold and red). The row itself is what the list selects and goes to, so
     * neither side is underlined like a link of its own.
     */
    private class FailureCellRenderer(private val project: Project) :
        javax.swing.JPanel(),
        javax.swing.ListCellRenderer<LuaUnitRunIndex.CaseResult> {

        private val font = com.intellij.util.ui.JBFont.label()
        private val boldFont = font.deriveFont(java.awt.Font.BOLD)
        private val icon = javax.swing.JLabel()
        private val accent = javax.swing.JLabel()
        /** The values of a comparison, with the icon between them. */
        private val values = javax.swing.JPanel()
        /** An `error()`: its message after the icon. */
        private val before = javax.swing.JLabel()
        /** The case, the way the data block's "show tests" list shows it. */
        private val name = javax.swing.JLabel()
        private val folder = javax.swing.JLabel()
        /** True when the icon sits between the two values, false for an error. */
        private var pairLayout: Boolean? = null

        /** The dimmed colour of a shared part: the scheme's comment colour. */
        private val commentColor: java.awt.Color
            get() = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
                .globalScheme
                .getAttributes(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.LINE_COMMENT)
                ?.foregroundColor
                ?: com.intellij.ui.JBColor.GRAY

        init {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            border = com.intellij.util.ui.JBUI.Borders.empty(2, 4)
            isOpaque = true
            before.font = font
            accent.font = boldFont
            values.layout = javax.swing.BoxLayout(values, javax.swing.BoxLayout.X_AXIS)
            name.font = font
            folder.foreground = com.intellij.ui.JBColor.GRAY
            folder.font = font
        }

        /**
         * The icon is the separator of a comparison (`expected [icon]
         * actual`), so it lives between the two values, inside [values]; an
         * `error()` has no two values, so its icon goes first, as in the
         * editor hint. The order is rebuilt only when it changes.
         */
        private fun layoutFor(pair: Boolean) {
            if (pairLayout == pair) {
                return
            }
            pairLayout = pair
            // The icon belongs to [values] for a comparison and to this panel
            // for an `error()`: a component cannot sit in two containers, so it
            // leaves the one it was in before the order is rebuilt.
            values.removeAll()
            removeAll()
            if (pair) {
                add(values)
            } else {
                add(icon)
                add(before)
            }
            add(accent)
            add(javax.swing.Box.createHorizontalStrut(com.intellij.util.ui.JBUI.scale(8)))
            add(name)
            add(javax.swing.Box.createHorizontalStrut(com.intellij.util.ui.JBUI.scale(6)))
            add(folder)
            revalidate()
        }

        /**
         * One piece of a value, in its own colour and font. Every piece keeps
         * an empty line under it, so the common key and the two sides of the
         * comparison share one height: the list selects the whole row and a
         * piece is not a link of its own.
         */
        private fun segment(
            text: String,
            bold: Boolean,
            color: java.awt.Color?
        ): javax.swing.JLabel =
            javax.swing.JLabel(text).apply {
                font = if (bold) this@FailureCellRenderer.boldFont else this@FailureCellRenderer.font
                foreground = color
                border = com.intellij.util.ui.JBUI.Borders.emptyBottom(1)
            }

        /**
         * The values of a comparison, split exactly as the editor hint splits
         * them: the shared key dimmed, the icon of the test tree between the
         * two values, the value of the expected in the link colour and of the
         * actual bold and red.
         */
        private fun fillValues(pair: LuaUnitFailureText.Values) {
            values.removeAll()
            if (pair.common.isNotEmpty()) {
                values.add(segment(pair.common, false, commentColor))
            }
            if (pair.expected.isNotEmpty()) {
                values.add(segment(pair.expected, false, LuaUnitErrorColors.link))
            }
            // The icon is the separator of the two values, the very look the
            // editor hint has: the expected on its left, the actual on its right.
            values.add(icon)
            if (pair.actual.isNotEmpty()) {
                values.add(segment(pair.actual, true, LuaUnitErrorColors.text))
            }
        }

        override fun getListCellRendererComponent(
            list: javax.swing.JList<out LuaUnitRunIndex.CaseResult>?,
            value: LuaUnitRunIndex.CaseResult?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): java.awt.Component {
            val failure = value ?: return this
            val pair = LuaUnitFailureText.values(failure)
            layoutFor(pair != null)
            if (pair != null) {
                fillValues(pair)
                before.text = ""
                accent.text = ""
                icon.icon = LuaUnitFailureInlayHints.failureIcon(failure)
                icon.border = com.intellij.util.ui.JBUI.Borders.empty(0, 2)
            } else {
                // An error(): the icon goes first and the message is red, as
                // in the editor hint. The text is the failure's own message —
                // what the console reported — not the source line of the frame.
                before.text = LuaUnitFailureText.text(failure)
                before.foreground = LuaUnitErrorColors.text
                accent.text = ""
                icon.icon = LuaUnitFailureInlayHints.failureIcon(failure)
                icon.border = com.intellij.util.ui.JBUI.Borders.empty(0, 3)
            }
            name.text = failure.displayName
            folder.text = folderOf(project, failure)
            background = if (isSelected) {
                list?.selectionBackground ?: com.intellij.ui.JBColor.GRAY
            } else {
                list?.background ?: com.intellij.ui.JBColor.WHITE
            }
            return this
        }
    }
}
