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
import com.intellij.psi.PsiFile
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitCaseLines
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunIndex

/**
 * The cases a file is a part of: the way back from a fixture (a JSON file, a
 * module the case required) or from a test file of a non-Lua language.
 *
 * <p>This is the source of the platform's Related Symbol list for such files —
 * the plugin's own "Show Test(s)" entries are gone.
 */
internal object LuaUnitFileCases {

    /**
     * The cases that used [file] as a fixture, or the cases it declares (a
     * test file or a data module), or nothing. Read from the last run's index.
     */
    fun of(project: Project, file: PsiFile): List<LuaUnitRunIndex.CaseResult> {
        val virtualFile = file.virtualFile ?: return emptyList()
        if (virtualFile.isDirectory) {
            return emptyList()
        }
        val path = LuaUnitRunIndex.canonical(virtualFile.path)
        val index = LuaUnitRunIndex.getInstance(project)
        // A fixture (a JSON file a case read) first: the same file is never a
        // test file of its own. The stale records go: the header of the file
        // shows the same list, and the count must be that one.
        val used = index.testsUsing(path).filter(::alive)
        if (used.isNotEmpty()) {
            return used
        }
        // A Lua file is a test file or a module of the suite: the ways to its
        // tests are the lines of the file (a declaration, a failure), never
        // the whole-file list.
        if (file.language.isKindOf(com.tang.intellij.lua.lang.LuaLanguage.INSTANCE)) {
            return emptyList()
        }
        return index.casesDeclaredIn(path).filter(::alive)
    }

    /**
     * The record still points at a declaration of the file: the file may have
     * changed since the run, and a link of a dead case would take the reader
     * into the middle of another one.
     */
    fun alive(test: LuaUnitRunIndex.CaseResult): Boolean {
        if (test.fileLevel) {
            return true
        }
        val path = test.declarationFile.ifEmpty { test.testFile }
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            .findFileByPath(path) ?: return false
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            .getDocument(file) ?: return true
        return LuaUnitCaseLines.declares(document, test.declarationLine, test)
    }
}
