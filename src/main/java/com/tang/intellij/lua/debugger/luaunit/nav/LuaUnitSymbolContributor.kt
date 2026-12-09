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

import com.intellij.execution.testframework.PoolOfTestIcons
import com.intellij.icons.AllIcons
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitSymbols
import com.tang.intellij.lua.debugger.luaunit.nav.LuaUnitNavigation
import javax.swing.Icon

/**
 * Go to Symbol: the cases the manifest generates, next to the functions and
 * the classes of the short-name index.
 *
 * <p>Only the generated cases are contributed (see [LuaUnitSymbols]): a case
 * declared as a function is already a symbol, and the short-name index serves
 * it. A generated case is shown as `TestSuite:test_x`, with the file whose
 * loop builds it on the right, so two cases of the same name in two files
 * stay apart. A click goes to the data row the case is built from, the same
 * place the structure view and the tests tree open.
 */
class LuaUnitSymbolContributor : ChooseByNameContributor {

    override fun getNames(project: Project, checkScope: Boolean): Array<String> =
        LuaUnitSymbols.of(project).map { it.name }.toTypedArray()

    override fun getItemsByName(
        name: String,
        pattern: String,
        project: Project,
        checkScope: Boolean
    ): Array<NavigationItem> {
        val items = ArrayList<NavigationItem>()
        for (symbol in LuaUnitSymbols.of(project)) {
            if (symbol.name != name) {
                continue
            }
            val target = targetFor(project, symbol) ?: continue
            items.add(LuaUnitSymbolItem(project, symbol, target.first, target.second))
        }
        return items.toTypedArray()
    }

    /**
     * The file of the data row and the first letter of its name literal: the
     * `id`/`desc` value the case is named after.
     *
     * <p>The symbol is a [PsiElement] of its own so Search Everywhere draws it
     * the way it draws a function: the file name in the left column, the
     * project on the right. The client then navigates the element itself, not
     * the item's `navigate`, by its text offset — so that offset is placed on
     * the literal, not on the line start.
     */
    // ReadAction.computeBlocking exists only in IDEA 2026.2.
    @Suppress("DEPRECATION")
    private fun targetFor(project: Project, symbol: LuaUnitSymbols.Symbol): Pair<PsiFile, Int>? {
        val virtualFile = LocalFileSystem.getInstance().findFileByNioFile(symbol.file) ?: return null
        // ReadAction.computeBlocking exists only in IDEA 2026.2.
        @Suppress("DEPRECATION")
        return ReadAction.compute<Pair<PsiFile, Int>?, RuntimeException> {
            val file = PsiManager.getInstance(project).findFile(virtualFile) ?: return@compute null
            val offset = LuaUnitNavigation.offset(project, virtualFile, symbol.line) ?: 0
            file to offset
        }
    }
}

/**
 * One generated case of the Symbols list: the name and the location it shows,
 * and the data line it navigates to.
 *
 * <p>The item is a [PsiElement] by delegation to the data line: Search
 * Everywhere draws a Psi symbol with its file name in the left column and the
 * project on the right, and a plain [NavigationItem] is drawn differently.
 * The presentation and the navigation are the case's own.
 */
private class LuaUnitSymbolItem(
    private val project: Project,
    private val symbol: LuaUnitSymbols.Symbol,
    delegate: PsiElement,
    private val letterOffset: Int
) : PsiElement by delegate, NavigationItem {

    override fun getName(): String = symbol.name

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = symbol.presentable

        override fun getLocationString(): String = symbol.location

        override fun getIcon(unused: Boolean): Icon = presentationIcon()
    }

    /**
     * The icon of a Psi element: Search Everywhere asks the element itself,
     * not the presentation, and the tests tree paints an ignored case with
     * its own icon.
     */
    override fun getIcon(flags: Int): Icon = presentationIcon()

    private fun presentationIcon(): Icon =
        if (symbol.ignored) PoolOfTestIcons.IGNORED_ICON else AllIcons.Nodes.Test

    /**
     * The client navigates a Psi element by its own offset, so the offset of
     * the case's name is given to it: the file and the element are only a
     * shape that carries the name.
     */
    override fun getTextOffset(): Int = letterOffset

    override fun getTextRange(): TextRange = TextRange(letterOffset, letterOffset)

    override fun getNavigationElement(): PsiElement = this

    override fun navigate(requestFocus: Boolean) {
        LuaUnitNavigation.open(project, symbol.file, symbol.line, requestFocus)
    }

    override fun canNavigate(): Boolean = true

    override fun canNavigateToSource(): Boolean = true
}
