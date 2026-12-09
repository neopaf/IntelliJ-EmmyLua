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

package com.tang.intellij.lua.debugger.luaunit.protocol

import com.intellij.execution.configurations.GeneralCommandLine
import com.tang.intellij.lua.debugger.LuaPathLiterals
import com.tang.intellij.lua.debugger.luaunit.run.LuaUnitRunConfiguration
import com.tang.intellij.lua.psi.LuaFileUtil

/**
 * The Lua runner script the plugin ships and the Lua process it starts.
 *
 * <p>The runner lives inside the plugin (`luaunit/emmylua_luaunit.lua`), not in
 * the user's project: it is the same file for every project and it must not be
 * shadowed by one. `emmylua_diff.lua` is looked up next to it, so the runner
 * adds its own directory to `package.path`.
 */
object LuaUnitRunnerScript {

    const val RUNNER = "luaunit/emmylua_luaunit.lua"

    /** Separates the exact case names of a rerun inside one `--cases` value. */
    const val CASE_SEPARATOR: String = "\u0001"

    /**
     * Absolute path of the runner script.
     *
     * <p>The Lua scripts ship as a jar of their own (`lib/luaunit.jar`), so the
     * platform leaves a real file under `lib/` next to the plugin's main jar.
     * The class loader path (`plugin/classes/...`) only exists in a development
     * sandbox, where the scripts are not packed anywhere; both are tried.
     *
     * <p>When the script cannot be found at all, the run must fail with an
     * explanation rather than with a relative path: a plugin installed from its
     * inner jar alone (instead of the distribution, where `luaunit-*.jar` sits
     * in `lib/`) has no scripts, and Lua would only report that it cannot open
     * the relative path.
     */
    fun path(): String {
        val resolved = resolve(RUNNER)
        val logger = com.intellij.openapi.diagnostic.Logger.getInstance(LuaUnitRunnerScript::class.java)
        if (resolved == null) {
            val where = pluginDirectory()?.absolutePath ?: "<no plugin directory>"
            val jars = pluginJars().joinToString(", ") { it.absolutePath }.ifEmpty { "<none>" }
            logger.error("LuaUnit runner is not found; plugin directory: $where; jars: $jars")
            // ExecutionException is what the platform shows to the user as the
            // reason a run did not start (prepare() throws it the same way).
            throw com.intellij.execution.ExecutionException(
                "The LuaUnit runner script is missing from the plugin, so the tests cannot run: " +
                        "`luaunit-*.jar` is not in the plugin's `lib` folder. " +
                        "The plugin looks installed incompletely (a single jar instead of the " +
                        "distribution); reinstall it from its distribution zip."
            )
        }
        logger.info("LuaUnit runner: $resolved")
        return resolved
    }

    /** Directory of the runner; it is also the emmy diff module's directory. */
    fun directory(): String? = extractDirectory("luaunit")?.absolutePath

    /** Path of the mobdebug module the plugin bundles. */
    fun mobdebugDirectory(): String? = extractDirectory("debugger/mobdebug")?.absolutePath

    /**
     * The plugin directory as the platform sees it, from the loaded class.
     *
     * <p>The plugin's own `plugin.xml` is found first, and its location decides
     * the root: `<plugin>/classes/META-INF/plugin.xml` in a development sandbox,
     * `<plugin>/lib/<jar>!/META-INF/plugin.xml` in an installed plugin. A plugin
     * installed as a single jar straight into `plugins/` has no root of its own
     * (there is no `lib` folder around it), and `null` is returned.
     */
    private fun pluginDirectory(): java.io.File? {
        val pluginXml = LuaUnitRunnerScript::class.java.classLoader
            .getResource("META-INF/plugin.xml")
            ?: return null
        return when (pluginXml.protocol) {
            "file" -> {
                val metaInf = java.io.File(pluginXml.toURI()).parentFile ?: return null
                val owner = metaInf.parentFile ?: return null
                if (owner.name == "classes") owner.parentFile else owner
            }
            "jar" -> {
                val jar = java.io.File(
                    (pluginXml.openConnection() as java.net.JarURLConnection).jarFileURL.toURI()
                )
                // A normal install keeps the jars in `<plugin>/lib`; a jar that
                // sits in `plugins/` itself is the whole plugin.
                jar.parentFile?.takeIf { it.name == "lib" }?.parentFile
            }
            else -> null
        }
    }

    /**
     * The jar this class is loaded from.
     *
     * <p>Only a plugin installed as a single jar directly in `plugins/` has no
     * plugin directory; its own jar is then the only place the scripts could
     * come from, and it is tried as well.
     */
    private fun ownJar(): java.io.File? {
        val location = LuaUnitRunnerScript::class.java.protectionDomain
            ?.codeSource?.location ?: return null
        val file = java.io.File(location.toURI())
        return file.takeIf { it.isFile && it.name.endsWith(".jar") }
    }

    /**
     * A file of this plugin: the classes directory of a development sandbox
     * first (a plain file, readable from Lua), the unpacked copy of the
     * plugin's jars second.
     */
    private fun resolve(relativePath: String): String? {
        // Development sandbox: an unpacked classes directory.
        pluginDirectory()?.let { directory ->
            java.io.File(directory, "classes/$relativePath").takeIf { it.isFile }
                ?.let { return it.absolutePath }
            java.io.File(directory, relativePath).takeIf { it.isFile }
                ?.let { return it.absolutePath }
        }
        // The runner requires `emmylua_diff.lua` next to itself, so the whole
        // scripts directory is unpacked — never the runner file alone: the
        // directory stamp would then look complete without the diff module,
        // and its require would silently fall back to a stub.
        val name = relativePath.substringAfter('/')
        return extractDirectory(relativePath.substringBefore('/'))
            ?.resolve(name)?.takeIf { it.isFile }?.absolutePath
    }

    /**
     * A directory of this plugin, unpacked out of its jars.
     *
     * <p>`luaunit/` and `debugger/mobdebug/` are put on `package.path`, and a
     * Lua package path cannot point inside a jar, so the directory that
     * actually holds the `.lua` files is returned — a real one in a development
     * sandbox, an unpacked copy otherwise.
     *
     * <p>The unpack lives in a folder stamped by the jars' modification time:
     * a new build of the plugin never lands in the folder of an old one, and
     * a partial or stale copy cannot pass for a complete one.
     */
    private fun extractDirectory(relativePath: String): java.io.File? {
        // A development sandbox and an installed plugin keep their resources
        // as real folders — check them before looking inside the jars. A plugin
        // installed as one jar in `plugins/` has no directory at all; its
        // scripts can only come from the jars below.
        pluginDirectory()?.let { directory ->
            java.io.File(directory, "classes/$relativePath")
                .takeIf { it.isDirectory }?.let { return it }
            java.io.File(directory, relativePath)
                .takeIf { it.isDirectory }?.let { return it }
        }
        val stamp = pluginJars().maxOfOrNull { it.lastModified() } ?: return null
        val base = java.io.File(System.getProperty("java.io.tmpdir"), "emmylua-luaunit-$stamp")
        val target = java.io.File(base, relativePath)
        if (target.isDirectory && target.listFiles()?.isNotEmpty() == true) {
            return target
        }
        val prefix = "$relativePath/"
        for (jar in pluginJars()) {
            java.util.zip.ZipFile(jar).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { it.name.startsWith(prefix) && !it.isDirectory }
                    .toList()
                if (entries.isEmpty()) {
                    continue
                }
                for (entry in entries) {
                    val out = java.io.File(target, entry.name.removePrefix(prefix))
                    out.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                return target
            }
        }
        return null
    }

    /** The plugin's jars, our own scripts jar first. */
    private fun pluginJars(): List<java.io.File> {
        val jars = ArrayList<java.io.File>()
        pluginDirectory()?.let { directory ->
            java.io.File(directory, "lib")
                .listFiles { file -> file.name.endsWith(".jar") }
                ?.let { jars.addAll(it) }
        }
        // A plugin installed as one jar in `plugins/`: there is no `lib` to
        // list, so its own jar is the only candidate.
        ownJar()?.let { jar -> if (jars.none { it == jar }) jars.add(jar) }
        return jars.sortedByDescending { it.name.startsWith("luaunit") }
    }

    /**
     * The `-e` prelude that makes breakpoints work under Debug.
     *
     * <p>Every suite is a separate Lua process, so the debugger never sees Lua
     * unless the process opts in. The prelude loads the bundled mobdebug and
     * connects it to the IDE's debugger before the runner (and therefore any
     * test file) runs; the port is the one the debug session listens on.
     */
    fun debugPrelude(port: Int, workingDir: String?): String {
        // The path goes into a Lua string: a raw Windows separator would be an
        // escape sequence there and the directory would vanish from
        // `package.path` (see [LuaPathLiterals]).
        val path = LuaPathLiterals.packagePath(listOfNotNull(mobdebugDirectory(), workingDir))
        return "package.path = '$path' .. package.path " +
                "local ok, mob = pcall(require, 'mobdebug') " +
                "if ok then mob.start('127.0.0.1', $port) else io.stderr:write('[LuaUnit] mobdebug: ' .. tostring(mob) .. '\\n') end"
    }

    /** LuaUnit's own suite call in a test file (`luaunit.LuaUnit.run(...)`). */
    private val RUN_CALL = Regex("""LuaUnit\s*\.\s*run\s*\(""")

    /**
     * True when [file] starts the suite itself: its tail calls `LuaUnit.run`.
     * Such a file is run as the chunk of the interpreter, so its main chunk —
     * and every top-level local of the file — stays on the stack while the
     * cases run. A file without that call is loaded by the runner instead.
     */
    private fun runsItself(file: String, workingDir: String?): Boolean {
        val path = java.io.File(file).let {
            if (it.isAbsolute) it else java.io.File(workingDir ?: ".", file)
        }
        val text = try {
            path.readText()
        } catch (e: Exception) {
            return false
        }
        // A commented-out `-- os.exit(LuaUnit.run())` is not a call: only the
        // code part of a line is searched.
        return text.lineSequence().any { line ->
            RUN_CALL.containsMatchIn(line.substringBefore("--"))
        }
    }

    /**
     * The `-e` prelude that starts the runner before the test file.
     *
     * <p>The runner is executed only to install itself: it hooks `LuaUnit.run`
     * and the file readers, then returns. The test file itself is then the
     * chunk the interpreter runs as the main one, and its own trailing
     * `os.exit(LuaUnit.run(...))` calls the suite back. That is what keeps the
     * file's main chunk — and its top-level locals — alive while the cases run.
     */
    fun selfRunPrelude(): String {
        val runner = path()
        val dir = java.io.File(runner).parentFile.absolutePath
        return "package.path = '" + LuaPathLiterals.packagePath(listOf(dir)) + "' .. package.path " +
                "dofile('" + LuaPathLiterals.of(runner) + "')"
    }

    /**
     * The command line of one suite.
     *
     * <p>A file that starts the suite itself runs as the interpreter's main
     * chunk, with the runner loaded by a prelude and the case filter passed
     * through the environment. A file that does not is started as before:
     * `lua emmylua_luaunit.lua --file=... [--pattern=...]`.
     */
    fun commandLine(
        configuration: LuaUnitRunConfiguration,
        file: String,
        pattern: String?,
        debugPort: Int?,
        caseNames: List<String> = emptyList()
    ): GeneralCommandLine {
        val workingDir = configuration.workingDirOrDefault()
        val commandLine = GeneralCommandLine(configuration.expandMacros(configuration.interpreter.trim()))
        commandLine.withWorkDirectory(workingDir)
        commandLine.withCharset(Charsets.UTF_8)

        configuration.extraArgs?.let {
            if (it.isNotBlank()) {
                commandLine.addParameters(it.trim().split(Regex("\\s+")))
            }
        }
        commandLine.withEnvironment(configuration.envs.envs)

        val runner = path()
        if (debugPort != null) {
            commandLine.addParameters("-e", debugPrelude(debugPort, workingDir))
        }

        // A file that starts the suite itself runs as the interpreter's main
        // chunk: its top-level locals stay alive while its cases run, so a
        // failure snapshot can read them. A file that does not (a plain
        // script) is loaded by the runner, as it always was.
        if (runsItself(file, workingDir)) {
            commandLine.addParameters("-e", selfRunPrelude())
            commandLine.addParameter(file)
            if (!pattern.isNullOrBlank()) {
                commandLine.withEnvironment("EMLUA_PATTERN", pattern)
            }
            if (caseNames.isNotEmpty()) {
                commandLine.withEnvironment("EMLUA_CASES", caseNames.joinToString(CASE_SEPARATOR))
            }
            return commandLine
        }

        commandLine.addParameters(runner)
        commandLine.addParameter("--file=$file")
        if (!pattern.isNullOrBlank()) {
            commandLine.addParameter("--pattern=$pattern")
        }
        if (caseNames.isNotEmpty()) {
            commandLine.addParameter("--cases=" + caseNames.joinToString(CASE_SEPARATOR))
        }
        return commandLine
    }
}
