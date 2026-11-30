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
package io.github.dendygrobovshik.kardman.kernel

import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertTrue

class RdmaWidgetGeneratorTest {

    private fun id(name: String, pkg: String = "com.example.kernel") = RdmaBridgeNames.nativeId(pkg, name)

    private fun textWidget() = RdmaFunctionInfo(
        name = "Text",
        qualifiedName = "com.example.kernel.Text",
        facadeClass = "com.example.kernel.WidgetsKt",
        composable = true,
        parameters = listOf(
            RdmaParameterInfo("text", RdmaTypeRef(RdmaType.Primitive("kotlin.String"))),
            RdmaParameterInfo("color", RdmaTypeRef(RdmaType.Ref("com.example.kernel.Color"), nullable = true)),
            RdmaParameterInfo("fontSize", RdmaTypeRef(RdmaType.Ref("com.example.kernel.Dp"))),
        ),
        returnType = RdmaTypeRef(RdmaType.UnitType),
    )

    private fun generate(widgets: List<RdmaFunctionInfo>): Pair<Map<String, String>, Map<String, String>> {
        val cpp = mutableMapOf<String, ByteArrayOutputStream>()
        val kt = mutableMapOf<String, ByteArrayOutputStream>()
        RdmaWidgetGenerator(
            { fileName, _ -> ByteArrayOutputStream().also { cpp[fileName] = it } },
            { fileName, _ -> ByteArrayOutputStream().also { kt[fileName] = it } },
        ).generate(widgets)
        return Pair(
            cpp.mapValues { it.value.use { it.toString("UTF-8") } },
            kt.mapValues { it.value.use { it.toString("UTF-8") } },
        )
    }

    @Test
    fun `same widget name in different Kotlin packages registers separate native entries`() {
        val widgets = listOf("pkg.a", "pkg.A").map { pkg ->
            textWidget().copy(qualifiedName = "$pkg.Text", facadeClass = "$pkg.WidgetsKt")
        }
        val (cpp, kt) = generate(widgets)
        val bridge = cpp.getValue("RdmaWidgetBridge.cpp")
        assertTrue(kt.keys.map { it.lowercase() }.distinct().size == kt.size)
        for ((index, widget) in widgets.sortedBy { it.qualifiedName }.withIndex()) {
            val pkg = widget.qualifiedName.substringBeforeLast('.')
            val entry = "w$index"
            val source = kt.values.single { "fun $entry(" in it }
            assertContains(source, "${widget.qualifiedName}(")
            assertContains(bridge, "g_widgetCache.widget_${id("Text", pkg)} = env->GetStaticMethodID(g_widgetCache.entriesClass, \"$entry\"")
            assertContains(bridge, "pkg_${id("exports", pkg)}.setProperty(rt, \"${RdmaBridgeNames.widget("Text")}\"")
        }
    }

    @Test
    fun `kotlin entry types and imports RDMA ref params`() {
        val (_, kt) = generate(listOf(textWidget()))
        val entries = kt.values.single()
        assertContains(entries, "import com.example.kernel.Color")
        assertContains(entries, "import com.example.kernel.Dp")
        assertContains(entries, "fun w0(_p0: String?, _p1: com.example.kernel.Color?, _p2: com.example.kernel.Dp?) {")
        assertContains(entries, "color = color")
    }

    @Test
    fun `cpp marshals refs via common base state without concrete proxy headers`() {
        val (cpp, _) = generate(listOf(textWidget()))
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("RdmaWidgetBridge.cpp not generated")
        assertTrue(!bridge.contains("ColorProxy.h"), "should not include concrete proxy header")
        assertTrue(!bridge.contains("DpProxy.h"), "should not include concrete proxy header")
        assertContains(bridge, "static_pointer_cast<RdmaObjectNativeState>")
        assertTrue(!bridge.contains("ColorNativeState"), "should not reference concrete native state")
        assertTrue(!bridge.contains("DpNativeState"), "should not reference concrete native state")
        assertContains(bridge, "hasNativeState(r)")
    }

    @Test
    fun `jni cache uses LDMA class signatures for refs`() {
        val (cpp, _) = generate(listOf(textWidget()))
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertContains(bridge, "Lcom/example/kernel/Color;")
        assertContains(bridge, "Lcom/example/kernel/Dp;")
        assertContains(bridge, "Ljava/lang/String;")
    }

    @Test
    fun `nullable ref param keeps null default`() {
        val (cpp, _) = generate(listOf(textWidget()))
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertTrue(bridge.contains("jobject cpp_p1 = nullptr;"))
    }

    @Test
    fun `empty widget set skips FindClass to avoid missing Kt class`() {
        val (cpp, _) = generate(emptyList())
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertTrue(!bridge.contains("FindClass"), "no widgets => no FindClass for the empty entries class")
        assertContains(bridge, "void initWidgetJniCache(JNIEnv* env) {")
    }

    @Test
    fun `widget bridge captures host exceptions`() {
        val (cpp, _) = generate(listOf(textWidget()))
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertContains(bridge, "captureJniError", message = "widget bridge should capture JNI errors")
        assertContains(bridge, "RdmaResultKind::Error", message = "widget bridge should surface Error results")
        assertContains(bridge, "rdmaResultToJsi", message = "widget bridge should rethrow via rdmaResultToJsi")
    }

    @Test
    fun `list params marshal values and block handles`() {
        val widget = RdmaFunctionInfo(
            name = "NavigationPanel",
            qualifiedName = "com.example.kernel.NavigationPanel",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = listOf(
                RdmaParameterInfo("title", RdmaTypeRef(RdmaType.Primitive("kotlin.String"))),
                RdmaParameterInfo("actionLabels", RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Primitive("kotlin.String"))))),
                RdmaParameterInfo("actions", RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.FunctionType(emptyList(), RdmaTypeRef(RdmaType.UnitType)))))),
                RdmaParameterInfo("content", RdmaTypeRef(RdmaType.FunctionType(emptyList(), RdmaTypeRef(RdmaType.UnitType))), composable = true),
            ),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val (cpp, kt) = generate(listOf(widget))
        val entries = kt.values.single()
        assertContains(entries, "fun w0(_p0: String?, _p1: List<String>?, _p2: List<Long>?, _p3: Long)")
        // Composition-owned block holders (docs/design/runtime_rework.md §4.4).
        assertContains(entries, "val actions: List<() -> Unit> = rdmaRememberCallbackList(_p2!!)")
        assertContains(entries, "actionLabels = actionLabels")
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertContains(bridge, "materializeArray(e, r, jvm, listObj_1, \"kotlin.String\")")
        assertContains(bridge, "materializeArray(e, r, jvm, listObj_2, \"rdma.BlockId\")")
    }

    @Test
    fun `primitive params cross unboxed so the entry matches the JNI signature`() {
        val spacer = RdmaFunctionInfo(
            name = "Spacer",
            qualifiedName = "com.example.kernel.Spacer",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = listOf(
                RdmaParameterInfo("width", RdmaTypeRef(RdmaType.Primitive("kotlin.Double"))),
                RdmaParameterInfo("height", RdmaTypeRef(RdmaType.Primitive("kotlin.Double"))),
            ),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val (cpp, kt) = generate(listOf(spacer))
        val entries = kt.values.single()
        // A boxed `Double?` here made the JNI lookup `(DD...)V` fail at startup.
        assertContains(entries, "fun w0(_p0: Double, _p1: Double)")
        assertContains(entries, "val width: Double = _p0\n")
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertContains(bridge, "\"w0\", \"(DDLandroidx/compose/runtime/Composer;I)V\"")
    }

    @Test
    fun `defaulted value and content params resolve via mask`() {
        val widget = RdmaFunctionInfo(
            name = "TextWithDefault",
            qualifiedName = "com.example.kernel.TextWithDefault",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = listOf(
                RdmaParameterInfo("text", RdmaTypeRef(RdmaType.Primitive("kotlin.String")), hasDefault = true, defaultValue = "\"default\""),
                RdmaParameterInfo("content", RdmaTypeRef(RdmaType.FunctionType(emptyList(), RdmaTypeRef(RdmaType.UnitType))), composable = true, hasDefault = true, defaultValue = "{}"),
            ),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val (cpp, kt) = generate(listOf(widget))
        val entries = kt.values.single()
        assertContains(entries, "fun w0(_p0: String?, _p1: Long, mask: Int) {")
        assertContains(entries, "val text: String = if (mask and 1 != 0) (\"default\") else _p0!!")
        assertContains(entries, "val content: @Composable () -> Unit")
        assertContains(entries, "content = {}")
        val bridge = cpp["RdmaWidgetBridge.cpp"] ?: error("not generated")
        assertContains(bridge, "int mask = 0;")
        assertContains(bridge, "mask |= (1 << 0)")
        assertContains(bridge, "mask |= (1 << 1)")
        // The JNI cache signature includes the mask `I` after the params, before the composer.
        assertContains(bridge, "Ljava/lang/String;JI")
    }

    @Test
    fun `defaulted modifier ref and callback params resolve via mask`() {
        // The Compose shape: `Button(text, modifier: com.example.kernel.Modifier = Modifier(), onClick: () -> Unit = {})`.
        val widget = RdmaFunctionInfo(
            name = "Button",
            qualifiedName = "com.example.kernel.Button",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = listOf(
                RdmaParameterInfo("text", RdmaTypeRef(RdmaType.Primitive("kotlin.String"))),
                RdmaParameterInfo("modifier", RdmaTypeRef(RdmaType.Ref("com.example.kernel.Modifier")), hasDefault = true, defaultValue = "Modifier()"),
                RdmaParameterInfo("onClick", RdmaTypeRef(RdmaType.FunctionType(emptyList(), RdmaTypeRef(RdmaType.UnitType))), hasDefault = true, defaultValue = "{}"),
            ),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val (_, kt) = generate(listOf(widget))
        val entries = kt.values.single()
        assertContains(entries, "fun w0(_p0: String?, _p1: com.example.kernel.Modifier?, _p2: Long, mask: Int) {")
        // An omitted modifier is built on the kernel side: no crossing for the default.
        assertContains(entries, "val modifier: com.example.kernel.Modifier = if (mask and 2 != 0) (Modifier()) else _p1!!")
        assertContains(entries, "val onClick: () -> Unit = if (mask and 4 != 0) ({}) else rdmaRememberCallback0(_p2)")
    }
}
