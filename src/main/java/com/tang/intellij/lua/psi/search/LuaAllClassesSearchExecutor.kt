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

package com.tang.intellij.lua.psi.search

import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.util.Processor
import com.tang.intellij.lua.ty.ITyClass
import com.tang.intellij.lua.ty.createSerializedClass

/**
 *
 * Created by tangzx on 2017/3/29.
 */
class LuaAllClassesSearchExecutor : QueryExecutorBase<ITyClass, LuaAllClassesSearch.SearchParameters>() {
    override fun processQuery(searchParameters: LuaAllClassesSearch.SearchParameters, processor: Processor<in ITyClass>) {
        val project = searchParameters.project
        // See LuaClassInheritorsSearchExecutor: the query is executed synchronously, so a
        // NonBlockingReadAction with inSmartMode cannot wait and fails instead. Names come
        // from a stub index, which is empty while the indexes are being built.
        if (!DumbService.getInstance(project).canRunSmart())
            return
        ReadAction.compute<Unit, RuntimeException> {
            LuaShortNamesManager.getInstance(project).processClassNames(project, Processor { typeName ->
                //todo no TySerializedClass
                processor.process(createSerializedClass(typeName))
            })
        }
    }
}
