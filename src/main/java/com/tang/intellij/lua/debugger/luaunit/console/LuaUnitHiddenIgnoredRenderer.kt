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

import com.intellij.execution.testframework.PoolOfTestIcons
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.sm.SmRunnerBundle
import com.intellij.execution.testframework.sm.runner.SMTRunnerNodeDescriptor
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.openapi.util.TextRange
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.speedSearch.SpeedSearchSupply
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.tang.intellij.lua.debugger.luaunit.editor.marker.LuaUnitStatusIcons
import java.awt.Component
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreeCellRenderer

/**
 * The platform's tests-tree renderer with two corrections at paint time.
 *
 * <p>A case is painted by its short name and, to the right of it, the
 * description in grey, the way the structure view shows it — the proxy name
 * carries the full LuaUnit name (`Suite.test_x`), which the tree's incremental
 * search matches. Only the painted text is split and shortened; the search
 * text stays whole.
 *
 * <p>A group that holds ignored cases keeps the "passed with ignored" icon
 * after the user hides ignored tests. The "show ignored" toggle only filters
 * the tree; the proxies stay, and a group's state — the icon comes from it —
 * is fixed when its suite finishes, so the mark would never go away. With
 * ignored tests hidden there is nothing to signal: the group is painted as a
 * plain passed one.
 *
 * <p>Every node the platform paints with the failed crossed circle — a failed
 * case and a group that holds failed cases alike — takes the plugin's
 * not-equal circle instead, the same mark the editor hint and the structure
 * view show (see [LuaUnitStatusIcons.resultIcon]): the cross says "failed",
 * the not-equal mark says what the assertion said. A node with errors keeps
 * the platform's own mark — the red exclamation or the crossed circle with the
 * error badge — because "something else broke here too" is a different fact,
 * which the not-equal mark cannot carry.
 */
class LuaUnitHiddenIgnoredRenderer(
    private val delegate: TreeCellRenderer,
    private val properties: TestConsoleProperties,
    private val caseText: (SMTestProxy) -> CaseText? = { null }
) : TreeCellRenderer {

    /** The painted parts of a case: its name and its description. */
    class CaseText(val name: String, val description: String)

    override fun getTreeCellRendererComponent(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean
    ): Component {
        val component = delegate.getTreeCellRendererComponent(
            tree, value, selected, expanded, leaf, row, hasFocus
        )
        if (component !is ColoredTreeCellRenderer) {
            return component
        }
        val proxy = proxyOf(value)
        if (proxy != null) {
            paintCaseText(tree, component, proxy, selected)
            // The platform painted its failed crossed circle from the proxy's
            // state; that mark, on a case and on a group alike, becomes the
            // plugin's not-equal circle. A node with errors is painted with a
            // different platform icon and keeps it.
            if (component.icon === PoolOfTestIcons.FAILED_ICON) {
                component.icon = LuaUnitStatusIcons.resultIcon(true)
            }
        }
        if (!hidesIgnored() || proxy == null) {
            return component
        }
        if (!proxy.isLeaf && proxy.isIgnored) {
            component.icon = PoolOfTestIcons.PASSED_ICON
            component.setAccessibleStatusText(
                SmRunnerBundle.message("sm.test.runner.ui.tests.tree.presentation.accessible.status.passed")
            )
        }
        return component
    }

    /**
     * Replaces the "full name (description)" the delegate printed with the
     * short name and the description in the muted colour. The icon, the
     * status text and the selection the delegate set are kept.
     */
    private fun paintCaseText(
        tree: JTree,
        component: ColoredTreeCellRenderer,
        proxy: SMTestProxy,
        selected: Boolean
    ) {
        val text = caseText(proxy) ?: return
        val icon = component.icon
        component.clear()
        component.icon = icon
        component.append(text.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        if (text.description.isNotEmpty()) {
            component.append("  " + text.description, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        // The delegate's speed search highlighting went away with clear(): put
        // it back, so the typed text is highlighted the way the structure view
        // highlights it. The search matches the full LuaUnit name, while the
        // painted one is short — the match is translated (see [paintedRanges]).
        applySearchHighlight(tree, component, proxy, text, selected)
    }

    /** Puts the speed search highlight of [text] on the painted parts. */
    private fun applySearchHighlight(
        tree: JTree,
        component: ColoredTreeCellRenderer,
        proxy: SMTestProxy,
        text: CaseText,
        selected: Boolean
    ) {
        val supply = SpeedSearchSupply.getSupply(tree) ?: return
        val ranges = ArrayList<TextRange>(paintedRanges(proxy.name, text.name, supply))
        if (text.description.isNotEmpty()) {
            // The description is painted after the name and two spaces.
            val shift = text.name.length + 2
            supply.matchingFragments(text.description)?.forEach { range ->
                ranges.add(TextRange(range.startOffset + shift, range.endOffset + shift))
            }
        }
        if (ranges.isEmpty()) {
            return
        }
        SpeedSearchUtil.applySpeedSearchHighlighting(component, ranges, selected)
    }

    /**
     * The fragments of the search pattern in the painted name, taken from the
     * full name the search matches. `test_veon_cr` is found in
     * `Suite.test_veon_ccri`, but only `veon_cr` of it has painted characters:
     * the part of the match that falls on the dropped prefix is cut, and the
     * rest is highlighted, so the found row shows where it matched.
     */
    private fun paintedRanges(
        full: String,
        painted: String,
        supply: SpeedSearchSupply
    ): List<TextRange> {
        val shift = full.length - painted.length
        if (shift < 0 || !full.endsWith(painted)) {
            // Not a shortened suffix (a discovery failure names the file):
            // the search matches the painted text itself.
            return supply.matchingFragments(painted)?.toList().orEmpty()
        }
        return supply.matchingFragments(full)?.mapNotNull { range ->
            val start = maxOf(0, range.startOffset - shift)
            val end = minOf(painted.length, range.endOffset - shift)
            if (start >= end) null else TextRange(start, end)
        }.orEmpty()
    }

    private fun hidesIgnored(): Boolean = TestConsoleProperties.HIDE_IGNORED_TEST.value(properties)

    private fun proxyOf(value: Any?): SMTestProxy? {
        val node = value as? DefaultMutableTreeNode ?: return null
        val descriptor = node.userObject as? SMTRunnerNodeDescriptor ?: return null
        return descriptor.element
    }
}
