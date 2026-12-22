package com.script

import org.mozilla.javascript.Context
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.ScriptableObject
import com.script.rhino.RhinoScriptEngine

/**
 * JS bindings 容器 — 持有注入到 Rhino 脚本执行上下文的变量。
 *
 * 构造时先挂到引擎的 [com.script.rhino.RhinoTopLevel]，以便 Java 值在注入阶段有完整的
 * Rhino host scope；[RhinoScriptEngine.getRuntimeScope] 在实际执行前会替换为本次请求的
 * 独立 top level，避免 jsLib 修改标准对象原型后污染其他书源。
 *
 * [RhinoTopLevel] 继承自 [org.mozilla.javascript.ImporterTopLevel]，内置
 * `importClass` / `importPackage` 等全局函数，书源 JS 里写
 * `importClass(Packages.java.net.URL)` 能正常工作。
 *
 * 注意：[RhinoScriptEngine] 是 Kotlin `object`，其 `init` 块先于任何成员访问执行，
 * 所以 [topLevel] 在首次构造 ScriptBindings 时必定已初始化。
 */
class ScriptBindings : NativeObject() {

    companion object {
        /**
         * 注入阶段使用的默认 prototype。实际脚本 scope 会由引擎换成独立的
         * RhinoTopLevel；该默认值只保证构造和 Java 值转换时具备
         * importClass / importPackage 等 host helper。
         */
        private val rhinoTopLevel: ScriptableObject by lazy {
            val cx = Context.enter()
            try {
                RhinoScriptEngine.topLevel
            } finally {
                Context.exit()
            }
        }
    }

    init {
        prototype = rhinoTopLevel
    }

    operator fun set(key: String, value: Any?) {
        Context.enter()
        try {
            put(key, this, Context.javaToJS(value, this))
        } finally {
            Context.exit()
        }
    }

    operator fun set(index: Int, value: Any?) {
        Context.enter()
        try {
            put(index, this, Context.javaToJS(value, this))
        } finally {
            Context.exit()
        }
    }

    fun put(key: String, value: Any?) {
        set(key, value)
    }
}
