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

import com.intellij.codeInsight.intention.IntentionShortcuts
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.keymap.KeymapManager
import com.tang.intellij.lua.debugger.luaunit.editor.intent.LuaUnitShowDiffIntention

/**
 * Drops the intention shortcuts an earlier build of the plugin wrote into the
 * active keymap.
 *
 * <p>Those records were added at runtime (`Keymap.addShortcut`) and outlived
 * the code that made them: the Keymap settings kept a key next to "View
 * assertEquals Difference" and reported a conflict with the platform action
 * that owned the same key. The plugin binds no intention key now, so the
 * records are removed once. Only the keys the plugin itself could have copied
 * (the platform actions it borrowed from) are touched: a key the user assigned
 * to an intention by hand stays.
 */
object LuaUnitKeymapCleanup {

    /** The id of the platform's "Related Symbol" action. */
    private const val RELATED_SYMBOL_ACTION = "GotoRelated"

    fun run() {
        val borrowedFrom = listOf(
            IdeActions.ACTION_GOTO_DECLARATION,
            IdeActions.ACTION_SHOW_DIFF_COMMON,
            RELATED_SYMBOL_ACTION
        )
        // The platform builds the wrapper action id from the intention's class
        // name (`IntentionActionAsAction_<FQN>`), not from its text.
        val intentions = listOf(
            IntentionShortcuts.WRAPPER_PREFIX + LuaUnitShowDiffIntention::class.java.name,
            // Show Related Symbol is no longer an intention; the id is kept
            // here only to drop the key an earlier build wrote for it.
            IntentionShortcuts.WRAPPER_PREFIX +
                "com.tang.intellij.lua.debugger.luaunit.LuaUnitShowRelatedSymbolIntention"
        )

        val keymap = KeymapManager.getInstance().activeKeymap
        val platform = borrowedFrom.flatMap { keymap.getShortcuts(it).toList() }
        for (id in intentions) {
            for (shortcut in keymap.getShortcuts(id)) {
                if (platform.any { it == shortcut }) {
                    keymap.removeShortcut(id, shortcut)
                }
            }
        }
    }
}
