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

@file:Suppress("MemberVisibilityCanBePrivate", "UNUSED_PARAMETER")

package com.tang.intellij.lua.debugger.emmy

import com.google.gson.Gson

enum class MessageCMD {
    Unknown,

    InitReq,
    InitRsp,

    ReadyReq,
    ReadyRsp,

    AddBreakPointReq,
    AddBreakPointRsp,

    RemoveBreakPointReq,
    RemoveBreakPointRsp,

    ActionReq,
    ActionRsp,

    EvalReq,
    EvalRsp,

    // lua -> ide
    BreakNotify,
    AttachedNotify,

    StartHookReq,
    StartHookRsp,

    LogNotify,
}

interface IMessage {
    val cmd: Int
    fun toJSON(): String
}

open class Message(cmdName: MessageCMD) : IMessage {
    override val cmd = cmdName.ordinal

    override fun toJSON(): String {
        return Gson().toJson(this)
    }

    companion object {
        private var seqCount = 0

        fun makeSeq(): Int {
            return seqCount++
        }
    }
}

class InitMessage(val emmyHelper: String, val ext: Array<String>) : Message(MessageCMD.InitReq)

enum class DebugAction {
    Break,
    Continue,
    StepOver,
    StepIn,
    StepOut,
    Stop,
}

class DebugActionMessage(actionName: DebugAction) : Message(MessageCMD.ActionReq) {
    val action = actionName.ordinal
}

enum class LuaValueType {
    TNIL,
    TBOOLEAN,
    TLIGHTUSERDATA,
    TNUMBER,
    TSTRING,
    TTABLE,
    TFUNCTION,
    TUSERDATA,
    TTHREAD,

    GROUP,
}

class VariableValue(val name: String,
                    val nameType: Int,
                    val value: String,
                    val valueType: Int,
                    val valueTypeName: String,
                    val cacheId: Int,
                    val children: List<VariableValue>?,
                    /** Where the value is defined in the sources, when it names a
                     *  place: a function's `debug.getinfo` position, a place the
                     *  "Jump to Source" action of the debugger tree opens. */
                    val sourceFile: String? = null,
                    val sourceLine: Int = 0,
                    /** The source text [`sourceFile`] names, when the plain value
                     *  text is hidden because the same text is the row's source
                     *  link instead: what the link shows (see
                     *  [com.tang.intellij.lua.debugger.emmy.value.LuaXValue.addSourceJumpLink]). */
                    val sourceLinkText: String? = null) {
    val nameTypeValue: LuaValueType get() {
        return LuaValueType.values().find { it.ordinal == nameType } ?: LuaValueType.TSTRING
    }

    val nameValue: String get() {
        if (nameTypeValue == LuaValueType.TSTRING)
            return name
        return "[$name]"
    }

    val valueTypeValue: LuaValueType get() {
        return LuaValueType.values().find { it.ordinal == valueType } ?: LuaValueType.TSTRING
    }

    val fake: Boolean get() {
        return valueTypeValue > LuaValueType.TTHREAD
    }
}

class Stack(
        val file: String,
        val line: Int,
        val functionName: String,
        val level: Int,
        val localVariables: List<VariableValue>,
        val upvalueVariables: List<VariableValue>
)

class BreakNotify(val stacks: List<Stack>)

class EvalReq(val expr: String, val stackLevel: Int, val cacheId: Int, val depth: Int) : Message(MessageCMD.EvalReq) {
    val seq = makeSeq()
}

class EvalRsp(val seq: Int, val success: Boolean, val error: String?, val value: VariableValue?)

class BreakPoint(val file: String, val line: Int, val condition: String? = null, val logMessage: String? = null, hitCondition: String? = null, runToHere: Boolean = false)

class AddBreakPointReq(val breakPoints: List<BreakPoint>) : Message(MessageCMD.AddBreakPointReq)

class RemoveBreakPointReq(val breakPoints: List<BreakPoint>) : Message(MessageCMD.RemoveBreakPointReq)

class LogNotify(val type: Int, val message: String)

class AttachedNotify(val state: Long)