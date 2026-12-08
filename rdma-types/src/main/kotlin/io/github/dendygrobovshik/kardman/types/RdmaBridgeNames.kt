/*
 * Copyright 2026 DendyGrobovshik
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.dendygrobovshik.kardman.types

/** Wire names shared by plugin stubs, kernel polyfills and both host generators. */
object RdmaBridgeNames {
    private const val PREFIX = "rdmaZ"

    // A dot is the only source of '_'. Z introduces an escape, and Zs separates components.
    // This preserves ordinary package spelling while distinguishing a.b_c from a_b.c.
    private fun encode(value: String): String = buildString {
        for (c in value) when (c) {
            '.' -> append('_')
            '_' -> append("Zu")
            'Z' -> append("ZZ")
            in 'a'..'z', in 'A'..'Y', in '0'..'9' -> append(c)
            else -> append("Zx").append(c.code.toString(16).padStart(4, '0'))
        }
    }

    fun packageObject(pkg: String): String = "RDMA_" + encode(pkg)

    fun function(name: String): String =
        if (name.startsWith(PREFIX) || name == "__proto__" || !plainName.matches(name))
            PREFIX + "fn_" + encode(name)
        else name

    fun factory(cls: String) = PREFIX + "new_" + encode(cls)
    fun widget(name: String) = PREFIX + "widget_" + encode(name)
    fun widgetMethod(cls: String, method: String) = PREFIX + "widgetMethod_" + pair(cls, method)
    fun async(name: String) = PREFIX + "async_" + encode(name)
    fun asyncMethod(cls: String, method: String) = PREFIX + "asyncMethod_" + pair(cls, method)
    fun staticMember(cls: String, member: String) = PREFIX + "static_" + pair(cls, member)
    fun enumOrdinal(cls: String) = PREFIX + "ordinal_" + encode(cls)
    fun enumValueOf(cls: String) = PREFIX + "valueOf_" + encode(cls)
    fun getter(prop: String) = PREFIX + "get_" + encode(prop)
    fun setter(prop: String) = PREFIX + "set_" + encode(prop)
    fun nativeId(pkg: String, name: String) = "n" + pair(pkg, name)

    private fun pair(first: String, second: String) = encode(first) + "Zs" + encode(second)
    private val plainName = Regex("[A-Za-z_][A-Za-z0-9_]*")
}
