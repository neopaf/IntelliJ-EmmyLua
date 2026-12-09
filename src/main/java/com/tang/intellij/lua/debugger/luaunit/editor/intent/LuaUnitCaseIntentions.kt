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

package com.tang.intellij.lua.debugger.luaunit.editor.intent

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitCaseLines
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitDataRows
import com.tang.intellij.lua.debugger.luaunit.editor.intent.declaredCasesAt
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex
import com.tang.intellij.lua.psi.LuaLiteralExpr

/**
 * The cases declared on [line] (1-based): a `function`/`desc`/`id` line, never
 * a line of the body. The declaration is read from the index and checked
 * against the line's text, so a moved or rewritten line declares nothing.
 *
 * <p>[offset] is the caret's place on the line: a `desc` literal is recognised
 * by it. This is the reader of the cases behind a declaration line for every
 * entry — the platform's Related Symbol list and the fixture block of the
 * editor.
 */
internal fun declaredCasesAt(
    project: Project,
    file: PsiFile,
    line: Int,
    offset: Int
): List<LuaUnitRunIndex.CaseResult> {
    val virtualFile = file.virtualFile ?: return emptyList()
    val document = PsiDocumentManager.getInstance(project).getDocument(file)
        ?: return emptyList()
    val path = LuaUnitRunIndex.canonical(virtualFile.path)
    val cases = LuaUnitRunIndex.getInstance(project).casesDeclaredIn(path)
    // The recorded line is the answer: editing a character of the declaration
    // (its `id`, a value) must not take the fixtures away from the line that
    // still is the declaration.
    val onLine = cases.filter { it.declarationLine == line }
    if (onLine.isNotEmpty()) {
        return onLine
    }
    val declared = cases.filter { LuaUnitCaseLines.declares(document, line, it) }
    if (declared.isNotEmpty()) {
        return declared
    }
    // A `desc = "..."` row names the case as well: it is a declaration anchor
    // for a generator that reads `desc` first.
    val element = file.findElementAt(offset)
    val literal = PsiTreeUtil.getParentOfType(element, LuaLiteralExpr::class.java, false)
    if (literal != null && LuaUnitDataRows.isEntryLiteral(literal)) {
        return cases.filter { it.declarationLine == line }
    }
    return emptyList()
}
