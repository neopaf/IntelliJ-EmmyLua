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

package com.tang.intellij.lua.debugger.luaunit.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitSourceLocation
import com.tang.intellij.lua.debugger.luaunit.console.LuaUnitTestLocator
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaTestManifest
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitCaseAtCaret
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitDataSources
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitProjectRoot
import com.tang.intellij.lua.debugger.luaunit.run.LOG_CATEGORY
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitConfigurationType
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunConfiguration
import java.nio.file.Files
import java.nio.file.Path

/**
 * "Run suite" / "Run case" entries for LuaUnit.
 *
 * <p>Inside a `run_tests.lua` the context is the whole suite: a "Run all tests"
 * entry appears on the first line and at any position of the file. In a test
 * file listed by such a manifest (or in a file of a directory that has one),
 * the context narrows to the test function or the `id = "..."` data entry the
 * caret is on — the case; elsewhere in the file, the whole file.
 *
 * <p>The run configuration is reused when one for the same scope already
 * exists (by [isConfigurationFromContext]), so the entry reuses the tab and
 * the settings of the previous run instead of piling up configurations.
 */
class LuaUnitRunConfigurationProducer : LazyRunConfigurationProducer<LuaUnitRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory =
        LuaUnitConfigurationType.getInstance().configurationFactories.first()

    override fun setupConfigurationFromContext(
        configuration: LuaUnitRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>
    ): Boolean {
        // A tests-tree node of a generated case points at the data row that
        // declares it, so the row alone cannot tell which test file builds the
        // case: the node's location names it (see [LuaUnitTestLocator]).
        if (configureGeneratedCaseFromTree(context, configuration)) {
            return true
        }
        return configureFor(sourceElement.get(), configuration)
    }

    /**
     * Builds the configuration of a tree node whose location is a data row: the
     * case of the generator file the node belongs to, not the data module as a
     * plain Lua script (which would run no test and open no tests tree).
     */
    private fun configureGeneratedCaseFromTree(
        context: ConfigurationContext,
        configuration: LuaUnitRunConfiguration
    ): Boolean {
        val location = context.location as? LuaUnitSourceLocation ?: return false
        val suite = location.generatedSuite ?: return false
        val caseName = location.generatedCase ?: return false
        val file = try {
            Path.of(suite)
        } catch (e: Exception) {
            return false
        }
        configuration.configureDataCases(listOf(file to caseName))
        return true
    }

    /**
     * Fills [configuration] for the element under the caret. The gutter marker
     * uses it too, so a click on the icon and the Alt+Enter entry build the
     * same configuration.
     */
    fun configureFor(element: PsiElement, configuration: LuaUnitRunConfiguration): Boolean {
        val file = element.containingFile ?: return false
        // The whole file is no case: a location of that kind must not settle
        // for a data module as a plain Lua script (see [isFileStart]).
        if (element is PsiFile) {
            return false
        }
        if (!file.virtualFile?.extension.equals("lua", ignoreCase = true)) {
            return false
        }
        val path = file.virtualFile ?: return false
        val diskPath = Path.of(path.path)
        val manifest = LuaTestManifest.findManifest(diskPath) ?: return false

        if (manifest == diskPath || isManifestName(path.name)) {
            configuration.configureScope(manifest, LuaUnitRunConfiguration.Kind.ALL, null, null)
            configuration.name = "All tests"
            return true
        }

        val fileInManifest = try {
            LuaTestManifest.files(manifest).any { it.toAbsolutePath().normalize() == diskPath.toAbsolutePath().normalize() }
        } catch (e: Exception) {
            false
        }
        if (!fileInManifest) {
            // A plain data module has no scope of its own: its first line is
            // every test file that builds cases from the module, and the
            // context there is all of them.
            if (isFileStart(file, element)) {
                val root = LuaUnitProjectRoot.of(manifest)
                val generators = if (root != null) {
                    LuaUnitDataSources.find(manifest, diskPath, root).map { it.file }
                } else {
                    emptyList()
                }
                if (generators.isNotEmpty()) {
                    configuration.configureFileSet(generators)
                    return true
                }
            }
            return false
        }

        // The first line of a test file is the file itself, the way the gutter
        // marker there is: the whole file, not a case that happens to start
        // on that line.
        if (isFileStart(file, element)) {
            configuration.configureFile(diskPath)
            return true
        }

        val caseName = LuaUnitCaseAtCaret.find(file, element)
        log("configureFor caseAtCaret=${caseName?.name} pattern=${caseName?.pattern} element=${element.text.take(40)}")
        if (caseName != null) {
            // scopeName must be the FULL case name ("TestSuite.test_x"): the
            // tree of a one-case run matches its node by it.
            configuration.configureScope(diskPath, LuaUnitRunConfiguration.Kind.CASE, caseName.pattern, caseName.pattern)
            configuration.name = caseName.name
        } else {
            configuration.configureScope(diskPath, LuaUnitRunConfiguration.Kind.FILE, null, null)
            configuration.name = path.name
        }
        return true
    }

    override fun isConfigurationFromContext(configuration: LuaUnitRunConfiguration, context: ConfigurationContext): Boolean {
        val matches = matchesContext(configuration, context)
        // The menu of a tests-tree node is built from these answers: when the
        // tree offers the wrong entry, this line says which configuration was
        // asked about, what the node's location was and what the answer was.
        com.intellij.openapi.diagnostic.Logger.getInstance(LOG_CATEGORY).info(
            "matches '${configuration.name}' kind=${configuration.scopeKind}" +
                    " scope=${configuration.scopeFile} name=${configuration.scopeName}" +
                    " selected=${configuration.selectedCases.size}" +
                    " location=${context.location?.javaClass?.simpleName}" +
                    " element=${context.psiLocation?.text?.take(40)?.replace('\n', ' ') ?: "none"}" +
                    " -> $matches"
        )
        return matches
    }

    private fun matchesContext(configuration: LuaUnitRunConfiguration, context: ConfigurationContext): Boolean {
        (context.location as? LuaUnitSourceLocation)?.let { location ->
            val suite = location.generatedSuite
            val caseName = location.generatedCase
            if (suite != null && caseName != null) {
                // A tree node of a generated case: the configuration is the one
                // that runs exactly this case of this generator file.
                val target = "$suite\u0000$caseName"
                return configuration.selectedCases == listOf(target)
            }
        }
        val element = context.psiLocation ?: return false
        val file = element.containingFile ?: return false
        val path = Path.of(file.virtualFile?.path ?: return false)
        if (configuration.scopeFile?.toAbsolutePath()?.normalize() != path.toAbsolutePath().normalize()) {
            // Only the manifest itself counts as the context of an All-tests
            // configuration: matching every test file of the manifest would
            // put a "Run <it>" entry on every marker of the project.
            return false
        }
        if (isManifestName(path.fileName.toString())) {
            return configuration.scopeKind == LuaUnitRunConfiguration.Kind.ALL
        }
        if (configuration.scopeKind == LuaUnitRunConfiguration.Kind.FILE) {
            // A file-scope configuration is the context of the file itself
            // (its first line, or a place that is no case at all), never of a
            // case inside it. Matching here regardless of the element let a
            // file configuration the user had already run (its tab says
            // "test_file.lua") win over the case entry on every case node of
            // that file, so the tree offered "Run 'test_file.lua'" where the
            // case itself was meant.
            return isFileStart(file, element) || LuaUnitCaseAtCaret.find(file, element) == null
        }
        if (configuration.scopeKind == LuaUnitRunConfiguration.Kind.ALL) {
            return false
        }
        val caseName = LuaUnitCaseAtCaret.find(file, element)
        return caseName != null && (
                caseName.pattern == configuration.scopeName ||
                        caseName.name == configuration.scopeName ||
                        caseName.pattern == configuration.casePattern)
    }

    private fun isManifestName(name: String): Boolean =
        LuaTestManifest.MANIFEST_NAMES.any { it == name }

    private fun log(message: String) {
        com.intellij.openapi.diagnostic.Logger.getInstance(LOG_CATEGORY).info(message)
    }

    /**
     * True when [element] sits on the very first leaf of [file] — the line the
     * file-scope marker and Alt+Enter entry belong to.
     *
     * <p>The element itself is never the file: a location that holds the whole
     * [PsiFile] (a case node whose line has no element, a fixture frame) is not
     * "the first line of the file", and treating it as one would build a run
     * of the data module the case lives in as a plain Lua script.
     */
    private fun isFileStart(file: PsiFile, element: PsiElement): Boolean {
        if (element is PsiFile || element.containingFile != file) {
            return false
        }
        val first = com.intellij.psi.util.PsiTreeUtil.getDeepestFirst(file)
        return first.textRange.startOffset == element.textRange.startOffset &&
                first.containingFile == element.containingFile
    }
}

private fun LuaUnitRunConfiguration.configureScope(
    path: Path,
    kind: LuaUnitRunConfiguration.Kind,
    name: String?,
    pattern: String?
) {
    scopePath = path.toString()
    scopeKind = kind
    scopeName = name
    casePattern = pattern
    selectedCases = emptyList()
    scopeFiles = emptyList()
    failedCases = emptyList()
    workingDir = LuaUnitProjectRoot.of(path)?.toString() ?: workingDir
}

/** The logger category of the whole LuaUnit integration: `idea.log` is
 *  filtered by it when a run or a tree entry misbehaves. */
private const val LOG_CATEGORY = "LuaUnit"
