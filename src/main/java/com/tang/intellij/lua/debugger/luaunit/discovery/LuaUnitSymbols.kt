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

package com.tang.intellij.lua.debugger.luaunit.discovery

import com.intellij.openapi.project.Project
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaTestManifest
import com.tang.intellij.lua.debugger.luaunit.discovery.LuaUnitProjectRoot
import com.tang.intellij.lua.debugger.luaunit.editor.intent.LuaUnitTextEdits
import com.tang.intellij.lua.debugger.luaunit.editor.intent.LuaUnitTexts
import com.tang.intellij.lua.debugger.luaunit.nav.LuaUnitTestCaseLookup
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The cases the manifest generates, as the Symbols list shows them.
 *
 * <p>Only the generated cases are here: a case declared as a function is
 * already a symbol of its own (the short-name index serves it), and a second
 * entry would show the same declaration twice.
 *
 * <p>A generated case has no declaration of its own — its name is built by a
 * generator loop and its data row sits in the required module. The one place
 * that tells two cases with the same name apart is the file the loop is in, so
 * every generated case is a separate symbol per generating file: the suite
 * file of the symbol is the file that requires the data module.
 */
object LuaUnitSymbols {

    /**
     * One generated case: the key the Symbols list filters by, the name and
     * the location it shows, and where a click goes.
     */
    class Symbol(
        /** The unique name the list filters by: section, suite file, case. */
        val name: String,
        /** What the list shows: `TestSuite:test_x`. */
        val presentable: String,
        /** What the list shows to the right: `ss7/hda_received.lua`. */
        val location: String,
        /** The data row the case is built from: where a click goes. */
        val file: Path,
        /** The 1-based line of [file]. */
        val line: Int,
        /** The row is commented out: the case never runs. */
        val ignored: Boolean
    )

    /** A project's symbols, valid while neither a test file nor the IDE edits changed. */
    private class CacheEntry(val stamp: Long, val symbols: List<Symbol>)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    /** The symbols of [project], served from the cache while nothing they read has changed. */
    fun of(project: Project): List<Symbol> {
        val basePath = project.basePath ?: return emptyList()
        val manifests = manifests(basePath)
        if (manifests.isEmpty()) {
            return emptyList()
        }
        // The manifest parse is cached by its own modification time; the
        // entries are read to know what the stamp has to cover.
        val groups = LinkedHashMap<Path, List<LuaTestManifest.Group>>()
        for (manifest in manifests) {
            groups[manifest] = try {
                LuaTestManifest.groups(manifest)
            } catch (e: Exception) {
                emptyList()
            }
        }
        var stamp = LuaUnitTextEdits.revision
        for (manifest in manifests) {
            stamp = stamp * 31L + LuaUnitTexts.stamp(manifest)
        }
        for (file in groups.values.flatten().flatMap { it.files }.distinct()) {
            stamp = stamp * 31L + LuaUnitTexts.stamp(file)
        }
        val key = basePath
        val hit = cache[key]
        if (hit != null && hit.stamp == stamp) {
            return hit.symbols
        }
        val fresh = collect(manifests, groups)
        cache[key] = CacheEntry(stamp, fresh)
        return fresh
    }

    /** The manifests the runner uses: the project root, then `tests/`. */
    private fun manifests(basePath: String): List<Path> =
        listOf(Path.of(basePath, "run_tests.lua"), Path.of(basePath, "tests", "run_tests.lua"))
            .filter { Files.isRegularFile(it) }

    private fun collect(
        manifests: List<Path>,
        groups: Map<Path, List<LuaTestManifest.Group>>
    ): List<Symbol> {
        val result = LinkedHashMap<String, Symbol>()
        for (manifest in manifests) {
            val root = LuaUnitProjectRoot.of(manifest) ?: manifest.parent ?: continue
            val manifestDirectory = manifest.toAbsolutePath().normalize().parent ?: root
            for (group in groups[manifest].orEmpty()) {
                for (suiteFile in group.files) {
                    val entries = try {
                        LuaUnitTestCaseLookup.entriesOf(suiteFile)
                    } catch (e: Exception) {
                        // A file that cannot be read has no symbols; the other
                        // files of the manifest are still served.
                        continue
                    }
                    for (entry in entries) {
                        if (!entry.generated) {
                            continue
                        }
                        val display = displayPath(root, manifestDirectory, entry.suiteFile)
                        val presentable = if (entry.owner.isEmpty()) {
                            entry.shortName
                        } else {
                            "${entry.owner}:${entry.shortName}"
                        }
                        val name = "$display:$presentable"
                        // The row's `id`/`desc` line, not its opening brace:
                        // that is where the gutter marker and the tests tree
                        // point, and where a click must land.
                        val line = if (entry.idLine > 0) entry.idLine else entry.line
                        result.getOrPut(name) {
                            Symbol(name, presentable, display, entry.file, line, entry.ignored)
                        }
                    }
                }
            }
        }
        return result.values.toList()
    }

    /**
     * The path shown to the right of a symbol: relative to the manifest's
     * directory, so the `tests/` every suite lives under carries no
     * information and is dropped (`tests/ss7/x.lua` -> `ss7/x.lua`).
     */
    private fun displayPath(root: Path, manifestDirectory: Path, file: Path): String {
        val absoluteRoot = try {
            root.toAbsolutePath().normalize()
        } catch (e: Exception) {
            return file.toString().replace('\\', '/')
        }
        val relative = try {
            absoluteRoot.relativize(file.toAbsolutePath().normalize())
        } catch (e: Exception) {
            return file.toString().replace('\\', '/')
        }
        var text = relative.toString().replace('\\', '/')
        val prefix = try {
            absoluteRoot.relativize(manifestDirectory.toAbsolutePath().normalize())
        } catch (e: Exception) {
            null
        }
        val prefixText = prefix?.toString()?.replace('\\', '/').orEmpty()
        if (prefixText.isNotEmpty() && text.startsWith("$prefixText/")) {
            text = text.substring(prefixText.length + 1)
        }
        return text
    }
}
