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

package com.tang.intellij.lua.debugger

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import com.tang.intellij.lua.debugger.app.LuaAppConfigurationType
import com.tang.intellij.lua.debugger.app.LuaAppRunConfiguration
import com.tang.intellij.lua.lang.LuaFileType
import com.tang.intellij.lua.project.LuaSourceRootManager
import com.tang.intellij.lua.psi.LuaFileUtil
import com.tang.intellij.lua.psi.LuaPsiFile

/**
 * Supports creating run configurations from context (by right-clicking a code element in the source editor or the project view).
 * Created by tangzx on 2017/6/3.
 */
class LuaRunConfigurationProducer : LazyRunConfigurationProducer<LuaAppRunConfiguration>() {

    override fun setupConfigurationFromContext(luaAppRunConfiguration: LuaAppRunConfiguration, configurationContext: ConfigurationContext, ref: Ref<PsiElement>): Boolean {
        val element = ref.get()
        val containingFile = element.containingFile as? LuaPsiFile ?: return false

        // A file of a LuaUnit suite belongs to the test runner: its gutter
        // markers come from LuaUnit, and a plain Lua run entry would only
        // duplicate them.
        val virtualFile = containingFile.virtualFile ?: return false
        val path = java.nio.file.Path.of(virtualFile.path)
        val manifest = com.tang.intellij.lua.debugger.luaunit.discovery.LuaTestManifest.findManifest(path)
        if (manifest != null) {
            val inSuite = try {
                com.tang.intellij.lua.debugger.luaunit.discovery.LuaTestManifest.files(manifest)
                    .any { it.toAbsolutePath().normalize() == path.toAbsolutePath().normalize() }
            } catch (e: Exception) {
                false
            }
            if (inSuite) {
                return false
            }
        }
        // A data module of a suite (a table of `id = "..."` rows its test files
        // build cases from) is no script of its own: running the module would
        // execute no test and open no tests tree. Its rows belong to the suite
        // files and are started from the tests tree or the gutter markers.
        if (manifest != null) {
            val manifestRoot = com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitProjectRoot.of(manifest)
            if (manifestRoot != null && com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitDataSources
                    .find(manifest, path, manifestRoot).isNotEmpty()
            ) {
                return false
            }
        }

        luaAppRunConfiguration.debuggerType = DebuggerType.Mob
        luaAppRunConfiguration.file = LuaFileUtil.getShortPath(element.project, containingFile.virtualFile)
        luaAppRunConfiguration.name = containingFile.name

        luaAppRunConfiguration.workingDir = workingDirectoryOf(element.project, containingFile)
        return true
    }

    /**
     * The directory the new configuration runs from: the closest Lua source
     * root of the file, otherwise the project root.
     *
     * <p>A project without Lua source roots (a plain `lua main.lua` run) would
     * otherwise get a configuration with an empty working directory, and the
     * run would resolve `require`s against the IDE's own directory.
     */
    private fun workingDirectoryOf(project: com.intellij.openapi.project.Project, file: LuaPsiFile): String? {
        val dir = file.parent?.virtualFile
        if (dir != null) {
            val rootManager = LuaSourceRootManager.getInstance(project)
            for (root in rootManager.getSourceRoots()) {
                if (root.url.startsWith(dir.url)) {
                    return root.canonicalPath
                }
            }
        }
        return project.basePath
    }

    override fun isConfigurationFromContext(luaAppRunConfiguration: LuaAppRunConfiguration, configurationContext: ConfigurationContext): Boolean {
        val element = configurationContext.psiLocation ?: return false
        val psiFile = element.containingFile
        if (psiFile == null || psiFile.fileType !== LuaFileType.INSTANCE)
            return false
        val file = luaAppRunConfiguration.virtualFile
        return psiFile.virtualFile == file
    }

    override fun getConfigurationFactory(): ConfigurationFactory {
        return LuaAppConfigurationType.getInstance().factory
    }
}
