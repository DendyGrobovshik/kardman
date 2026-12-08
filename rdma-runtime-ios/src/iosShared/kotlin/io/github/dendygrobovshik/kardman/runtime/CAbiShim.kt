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
@file:Suppress("FunctionName", "UNUSED_PARAMETER", "unused")
@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
    androidx.compose.runtime.InternalComposeApi::class,
    kotlin.ExperimentalStdlibApi::class,
)

package io.github.dendygrobovshik.kardman.runtime

import androidx.compose.runtime.Composer
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.ScopeUpdateScope
import androidx.compose.runtime.cache
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.native.EagerInitialization
import kotlin.native.concurrent.ThreadLocal
import kotlinx.cinterop.Arena
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value

/**
 * The Kotlin/Native C-ABI shim surface: the set of C-compatible functions the iOS
 * C++ backend calls. Each function is registered in the C++ function-pointer
 * registry at startup (see [_register]); objects cross as StableRef handles
 * (`COpaquePointer`); boxed values (`Any?`) cross as handles and are
 * classified/unboxed via [rdma_classifyValue] + the `rdma_valueAs*` getters.
 *
 * The Composer never crosses the boundary: every composer-taking operation reads
 * the currently-composing composer from [rdmaGetCurrentComposer].
 */

private fun <T : Any> T.handle(): COpaquePointer = StableRef.create(this).asCPointer()

private inline fun <reified T : Any> COpaquePointer.obj(): T = asStableRef<Any>().get() as T

fun rdma_disposeStableRef(handle: COpaquePointer) {
    handle.asStableRef<Any>().dispose()
}

// -------------------------------------------------- exception capture (thread-local)

@ThreadLocal
private var rdmaError: String? = null

/** Returns (and clears) the serialized Kotlin exception from this thread, if any. */
fun rdma_takeError(): CPointer<ByteVar>? {
    val e = rdmaError ?: return null
    rdmaError = null
    return rdmaStringToCStr(e)
}

private fun Throwable.rdmaSerialize(): String = buildString {
    append((this@rdmaSerialize::class.simpleName ?: "Throwable"))
    append(": ")
    append(message ?: "")
    append('\n')
    append(stackTraceToString())
}

// Runs [block], recording any Kotlin exception into the thread-local error buffer
// and returning [default]. C++ reads the buffer via rdma_takeError after the call.
// Public so generated per-module shims (RdmaCAbi.kt) can wrap host calls too.
fun <T> rdmaCaptureError(default: T, block: () -> T): T =
    try {
        block()
    } catch (e: Throwable) {
        rdmaError = e.rdmaSerialize()
        default
    }

// ----------------------------------------------- global uncaught handler

// Host-installed global handler (design §6). Set on the main thread before
// rdma_start(); read on the Hermes thread. The happens-before is established by the
// thread creation, so a plain var is safe (new memory model).
internal var rdmaGlobalUncaughtHandler: ((String, RdmaException) -> Unit)? = null

// Dispatcher registered in the C++ function registry and called by the C++ global
// handler (cAbiUncaughtHandler) with the serialized exception fields.
fun rdma_dispatchUncaught(
    pluginId: CPointer<ByteVar>?,
    type: CPointer<ByteVar>?,
    message: CPointer<ByteVar>?,
    stack: CPointer<ByteVar>?,
) {
    val handler = rdmaGlobalUncaughtHandler ?: return
    val ex = RdmaException(
        originalExceptionType = type?.toKString() ?: "Error",
        message = message?.toKString() ?: "",
        remoteStack = stack?.toKString() ?: "",
        cause = null,
    )
    handler(pluginId?.toKString() ?: "", ex)
}

// ------------------------------------------------------------- value boxing

fun rdma_boxInt(v: Int): COpaquePointer = StableRef.create(v as Any).asCPointer()

fun rdma_boxLong(v: Long): COpaquePointer = StableRef.create(v as Any).asCPointer()

fun rdma_boxDouble(v: Double): COpaquePointer = StableRef.create(v as Any).asCPointer()

fun rdma_boxFloat(v: Float): COpaquePointer = StableRef.create(v as Any).asCPointer()

fun rdma_boxBoolean(v: Boolean): COpaquePointer = StableRef.create(v as Any).asCPointer()

fun rdma_boxString(v: CPointer<ByteVar>?): COpaquePointer =
    StableRef.create(v?.toKString() ?: "").asCPointer()

fun rdma_boxObject(): COpaquePointer = StableRef.create(Any()).asCPointer()

fun rdma_boxJsValueHolder(id: Long): COpaquePointer = StableRef.create(JsValueHolder(id)).asCPointer()

fun rdma_boxIdentityKey(id: Long): COpaquePointer = StableRef.create(JsIdentityKey(id) as Any).asCPointer()

// ------------------------------------------------- classification + unboxing

fun rdma_classifyValue(handle: COpaquePointer?): Int {
    val v = handle?.obj<Any>()
    return when (v) {
        null -> 0
        is RdmaTypedState -> 1
        is MutableState<*> -> 1
        is JsValueHolder -> 2
        is Int -> 3
        is Long -> 4
        is Double -> 5
        is Float -> 6
        is Boolean -> 7
        is String -> 8
        Composer.Empty -> 10
        // `@RDMA` enum entries cross as their name string (types.md).
        is Enum<*> -> 11
        else -> 9
    }
}

fun rdma_valueAsInt(handle: COpaquePointer): Int = handle.obj<Any>() as Int

fun rdma_valueAsLong(handle: COpaquePointer): Long = handle.obj<Any>() as Long

fun rdma_valueAsDouble(handle: COpaquePointer): Double = handle.obj<Any>() as Double

fun rdma_valueAsFloat(handle: COpaquePointer): Float = handle.obj<Any>() as Float

fun rdma_valueAsBoolean(handle: COpaquePointer): Boolean = handle.obj<Any>() as Boolean

// Per-thread arena for returned C strings. The C++ side copies the bytes right away;
// the runtime clears the calling thread's arena after every top-level JS task and UI
// task (`rdma_clearStringArena`), so string crossings no longer accumulate memory and
// the two threads never share an arena (docs/design/runtime_rework.md §4.6).
@kotlin.native.concurrent.ThreadLocal
private object CStringArena {
    var arena = Arena()
}

/** Converts a Kotlin String to a NUL-terminated UTF-8 C string (valid until the thread's arena is cleared). */
fun rdmaStringToCStr(s: String): CPointer<ByteVar>? = s.cstr.getPointer(CStringArena.arena)

/**
 * [rdmaStringToCStr] for a value crossing to JS. A C string ends at the first U+0000, so such a
 * String fails loudly (captured and rethrown in JS) instead of arriving cut short.
 */
fun rdmaBoundaryCStr(s: String): CPointer<ByteVar>? {
    if ('\u0000' in s) throw IllegalArgumentException("a String containing U+0000 cannot cross to JS on iOS yet")
    return rdmaStringToCStr(s)
}

fun rdma_clearStringArena() {
    CStringArena.arena.clear()
    CStringArena.arena = Arena()
}

/** Converts a C string back to a Kotlin String (null becomes the empty string). */
fun rdmaToKString(cstr: CPointer<ByteVar>?): String = cstr?.toKString() ?: ""

fun rdma_valueAsString(handle: COpaquePointer): CPointer<ByteVar>? =
    rdmaStringToCStr(handle.obj<Any>() as String)

/** `@RDMA` enum entries cross as their name string (types.md). */
fun rdma_valueAsEnumName(handle: COpaquePointer): CPointer<ByteVar>? =
    rdmaStringToCStr((handle.obj<Any>() as Enum<*>).name)

fun rdma_valueAsJsValueId(handle: COpaquePointer): Long = (handle.obj<Any>() as JsValueHolder).id

/**
 * Returns a NEW owned handle to the same underlying value. Use when a handle
 * extracted from a live JS wrapper (whose StableRef is owned by that wrapper)
 * must cross into a store that consumes its handle.
 */
fun rdma_cloneHandle(handle: COpaquePointer): COpaquePointer =
    StableRef.create(handle.obj<Any>()).asCPointer()

// ---------------------------------------------------------- array / list access

fun rdma_arraySize(arrayHandle: COpaquePointer): Int = arrayHandle.obj<Array<Any?>>().size

fun rdma_arrayGet(arrayHandle: COpaquePointer, index: Int): COpaquePointer? {
    val elem = arrayHandle.obj<Array<Any?>>()[index]
    return elem?.handle()
}

fun rdma_listSize(listHandle: COpaquePointer): Int = listHandle.obj<List<Any?>>().size

fun rdma_listGet(listHandle: COpaquePointer, index: Int): COpaquePointer? {
    val elem = listHandle.obj<List<Any?>>()[index]
    return elem?.handle()
}

fun rdma_listSet(listHandle: COpaquePointer, index: Int, valueHandle: COpaquePointer?): COpaquePointer? {
    @Suppress("UNCHECKED_CAST")
    val list = listHandle.obj<Any>() as MutableList<Any?>
    val previous = list.set(index, valueHandle?.obj<Any>())
    // Kotlin `MutableList.set` returns the previous element (parity with the JNI backend).
    return previous?.handle()
}

fun rdma_listAdd(listHandle: COpaquePointer, valueHandle: COpaquePointer?) {
    @Suppress("UNCHECKED_CAST")
    (listHandle.obj<Any>() as MutableList<Any?>).add(valueHandle?.obj<Any>())
}

fun rdma_listRemoveAt(listHandle: COpaquePointer, index: Int): COpaquePointer? {
    @Suppress("UNCHECKED_CAST")
    // Kotlin `MutableList.removeAt` returns the removed element (parity with the JNI backend).
    return (listHandle.obj<Any>() as MutableList<Any?>).removeAt(index)?.handle()
}

fun rdma_listClear(listHandle: COpaquePointer) {
    @Suppress("UNCHECKED_CAST")
    (listHandle.obj<Any>() as MutableList<Any?>).clear()
}

fun rdma_listAddAt(listHandle: COpaquePointer, index: Int, valueHandle: COpaquePointer?) {
    @Suppress("UNCHECKED_CAST")
    (listHandle.obj<Any>() as MutableList<Any?>).add(index, valueHandle?.obj<Any>())
}

fun rdma_listRemoveValue(listHandle: COpaquePointer, valueHandle: COpaquePointer?): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (listHandle.obj<Any>() as MutableList<Any?>).remove(valueHandle?.obj<Any>())
}

fun rdma_listRemoveRange(listHandle: COpaquePointer, from: Int, to: Int) {
    @Suppress("UNCHECKED_CAST")
    val list = (listHandle.obj<Any>() as MutableList<Any?>)
    for (i in (to - 1) downTo from) list.removeAt(i)
}

fun rdma_listContains(listHandle: COpaquePointer, valueHandle: COpaquePointer?): Boolean =
    listHandle.obj<List<Any?>>().contains(valueHandle?.obj<Any>())

fun rdma_listIndexOf(listHandle: COpaquePointer, valueHandle: COpaquePointer?): Int =
    listHandle.obj<List<Any?>>().indexOf(valueHandle?.obj<Any>())

fun rdma_listLastIndexOf(listHandle: COpaquePointer, valueHandle: COpaquePointer?): Int =
    listHandle.obj<List<Any?>>().lastIndexOf(valueHandle?.obj<Any>())

fun rdma_listIsEmpty(listHandle: COpaquePointer): Boolean =
    listHandle.obj<List<Any?>>().isEmpty()

fun rdma_emptyList(): COpaquePointer = emptyList<Any?>().handle()

fun rdma_listCreate(handles: CPointer<LongVar>?, count: Int): COpaquePointer {
    val list = ArrayList<Any?>(count)
    var p = handles
    for (i in 0 until count) {
        val raw = p?.pointed?.value ?: 0L
        val h: COpaquePointer? = if (raw == 0L) null else raw.toCPointer<CPointed>()
        list.add(h?.let { it.obj<Any>() })
        // `rdma_listCreate` CONSUMES its element handles (they were created for it).
        if (h != null) rdma_disposeStableRef(h)
        p = p?.plus(1)
    }
    return list.handle()
}

@Suppress("UNCHECKED_CAST")
fun rdma_listSubList(listHandle: COpaquePointer, from: Int, to: Int): COpaquePointer? = rdmaCaptureError(null) {
    (listHandle.obj<Any>() as List<Any?>).subList(from, to).handle()
}

fun rdma_listToString(listHandle: COpaquePointer): CPointer<ByteVar>? =
    rdmaStringToCStr(listHandle.obj<List<Any?>>().toString())

fun rdma_listEquals(a: COpaquePointer, b: COpaquePointer): Boolean =
    a.obj<List<Any?>>() == b.obj<List<Any?>>()

fun rdma_listHashCode(listHandle: COpaquePointer): Int =
    listHandle.obj<List<Any?>>().hashCode()

fun rdma_listAddAll(listHandle: COpaquePointer, otherHandle: COpaquePointer): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (listHandle.obj<Any>() as MutableList<Any?>).addAll(otherHandle.obj<Collection<Any?>>())
}

fun rdma_listAddAllAt(listHandle: COpaquePointer, index: Int, otherHandle: COpaquePointer): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (listHandle.obj<Any>() as MutableList<Any?>).addAll(index, otherHandle.obj<Collection<Any?>>())
}

fun rdma_listRemoveAll(listHandle: COpaquePointer, otherHandle: COpaquePointer): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (listHandle.obj<Any>() as MutableList<Any?>).removeAll(otherHandle.obj<Collection<Any?>>())
}

fun rdma_listRetainAll(listHandle: COpaquePointer, otherHandle: COpaquePointer): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (listHandle.obj<Any>() as MutableList<Any?>).retainAll(otherHandle.obj<Collection<Any?>>())
}

fun rdma_listContainsAll(listHandle: COpaquePointer, otherHandle: COpaquePointer): Boolean =
    listHandle.obj<List<Any?>>().containsAll(otherHandle.obj<Collection<Any?>>())

fun rdma_arrayCreate(handles: CPointer<LongVar>?, count: Int): COpaquePointer {
    val arr = arrayOfNulls<Any?>(count)
    var p = handles
    for (i in 0 until count) {
        val raw = p?.pointed?.value ?: 0L
        val h: COpaquePointer? = if (raw == 0L) null else raw.toCPointer<CPointed>()
        arr[i] = h?.let { it.obj<Any>() }
        p = p?.plus(1)
    }
    return arr.handle()
}

// ------------------------------------------------------------- map access

fun rdma_mapSize(mapHandle: COpaquePointer): Int = mapHandle.obj<Map<Any?, Any?>>().size

fun rdma_mapGet(mapHandle: COpaquePointer, keyHandle: COpaquePointer?): COpaquePointer? {
    val value = mapHandle.obj<Map<Any?, Any?>>()[keyHandle?.obj<Any>()]
    return value?.handle()
}

fun rdma_mapPut(mapHandle: COpaquePointer, keyHandle: COpaquePointer?, valueHandle: COpaquePointer?): COpaquePointer? {
    @Suppress("UNCHECKED_CAST")
    val map = mapHandle.obj<Any>() as MutableMap<Any?, Any?>
    val previous = map.put(keyHandle?.obj<Any>(), valueHandle?.obj<Any>())
    // Kotlin `MutableMap.put`/`set` returns the previous value (`V?`) — parity with the JNI backend.
    return previous?.handle()
}

fun rdma_mapRemove(mapHandle: COpaquePointer, keyHandle: COpaquePointer?): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (mapHandle.obj<Any>() as MutableMap<Any?, Any?>).remove(keyHandle?.obj<Any>()) != null
}

/** Kotlin `MutableMap.remove(key)` returns the removed value (`V?`), not a boolean. */
fun rdma_mapRemoveEntry(mapHandle: COpaquePointer, keyHandle: COpaquePointer?): COpaquePointer? {
    @Suppress("UNCHECKED_CAST")
    return (mapHandle.obj<Any>() as MutableMap<Any?, Any?>).remove(keyHandle?.obj<Any>())?.handle()
}

fun rdma_mapContainsValue(mapHandle: COpaquePointer, valueHandle: COpaquePointer?): Boolean =
    mapHandle.obj<Map<Any?, Any?>>().containsValue(valueHandle?.obj<Any>())

fun rdma_mapClear(mapHandle: COpaquePointer) {
    @Suppress("UNCHECKED_CAST")
    (mapHandle.obj<Any>() as MutableMap<Any?, Any?>).clear()
}

fun rdma_mapContainsKey(mapHandle: COpaquePointer, keyHandle: COpaquePointer?): Boolean =
    mapHandle.obj<Map<Any?, Any?>>().containsKey(keyHandle?.obj<Any>())

fun rdma_mapIsEmpty(mapHandle: COpaquePointer): Boolean =
    mapHandle.obj<Map<Any?, Any?>>().isEmpty()

fun rdma_mapKeyAt(mapHandle: COpaquePointer, index: Int): COpaquePointer? {
    val key = mapHandle.obj<Map<Any?, Any?>>().keys.elementAt(index)
    return key?.handle()
}

fun rdma_mapValueAt(mapHandle: COpaquePointer, index: Int): COpaquePointer? {
    val value = mapHandle.obj<Map<Any?, Any?>>().values.elementAt(index)
    return value?.handle()
}

fun rdma_mapRemoveValue(mapHandle: COpaquePointer, valueHandle: COpaquePointer?): Boolean {
    @Suppress("UNCHECKED_CAST")
    return (mapHandle.obj<Any>() as MutableMap<Any?, Any?>).values.remove(valueHandle?.obj<Any>())
}

// Snapshot helpers (docs/design/runtime_rework.md §3.6): the keys / values of a map as
// one new list, so a JS-side iteration is one crossing instead of an index walk.
fun rdma_mapKeysToList(mapHandle: COpaquePointer): COpaquePointer =
    ArrayList<Any?>(mapHandle.obj<Map<Any?, Any?>>().keys).handle()

fun rdma_mapValuesToList(mapHandle: COpaquePointer): COpaquePointer =
    ArrayList<Any?>(mapHandle.obj<Map<Any?, Any?>>().values).handle()

// Keep each key and its value together; independently copied map views may have different orders.
fun rdma_mapEntriesToList(mapHandle: COpaquePointer): COpaquePointer? = rdmaCaptureError(null) {
    val map = mapHandle.obj<Map<Any?, Any?>>()
    val flat = ArrayList<Any?>(map.size * 2)
    for ((key, value) in map) {
        flat.add(key)
        flat.add(value)
    }
    flat.handle()
}

fun rdma_mapContainsEntry(mapHandle: COpaquePointer, keyHandle: COpaquePointer?, valueHandle: COpaquePointer?): Boolean =
    rdmaCaptureError(false) {
        val map = mapHandle.obj<Map<Any?, Any?>>()
        val key = keyHandle?.obj<Any>()
        map.containsKey(key) && map[key] == valueHandle?.obj<Any>()
    }

// `MutableMap.remove(key, value)`: removes the entry only when the key maps to an equal value.
fun rdma_mapRemoveKV(mapHandle: COpaquePointer, keyHandle: COpaquePointer?, valueHandle: COpaquePointer?): Boolean {
    @Suppress("UNCHECKED_CAST")
    val map = mapHandle.obj<Any>() as MutableMap<Any?, Any?>
    val key = keyHandle?.obj<Any>()
    if (!map.containsKey(key) || map[key] != valueHandle?.obj<Any>()) return false
    map.remove(key)
    return true
}

fun rdma_emptyMap(): COpaquePointer = emptyMap<Any?, Any?>().handle()

fun rdma_mapCreate(keys: CPointer<LongVar>?, values: CPointer<LongVar>?, count: Int): COpaquePointer {
    val map = LinkedHashMap<Any?, Any?>(count)
    var kp = keys
    var vp = values
    for (i in 0 until count) {
        val kraw = kp?.pointed?.value ?: 0L
        val vraw = vp?.pointed?.value ?: 0L
        val kh: COpaquePointer? = if (kraw == 0L) null else kraw.toCPointer<CPointed>()
        val vh: COpaquePointer? = if (vraw == 0L) null else vraw.toCPointer<CPointed>()
        map[kh?.let { it.obj<Any>() }] = vh?.let { it.obj<Any>() }
        // `rdma_mapCreate` CONSUMES its key/value handles (they were created for it).
        if (kh != null) rdma_disposeStableRef(kh)
        if (vh != null) rdma_disposeStableRef(vh)
        kp = kp?.plus(1)
        vp = vp?.plus(1)
    }
    return map.handle()
}

// ------------------------------------------------------------ composer proxy
// The composer is read from rdmaGetCurrentComposer() (set by RdmaComposeHost
// during Content/nativeInvokeScopeBlock); these take no composer argument.

fun rdma_composer_startRestartGroup(key: Int) {
    rdmaGetCurrentComposer()?.startRestartGroup(key)
}

fun rdma_composer_endRestartGroup(): COpaquePointer? =
    rdmaGetCurrentComposer()?.endRestartGroup()?.handle()

fun rdma_composer_startReplaceGroup(key: Int) {
    rdmaGetCurrentComposer()?.startReplaceGroup(key)
}

fun rdma_composer_endReplaceGroup() {
    rdmaGetCurrentComposer()?.endReplaceGroup()
}

fun rdma_composer_startMovableGroup(key: Int, dataKey: COpaquePointer?) {
    rdmaGetCurrentComposer()?.startMovableGroup(key, dataKey?.obj<Any>())
}

fun rdma_composer_endMovableGroup() {
    rdmaGetCurrentComposer()?.endMovableGroup()
}

fun rdma_composer_startReusableGroup(key: Int, dataKey: COpaquePointer?) {
    rdmaGetCurrentComposer()?.startReusableGroup(key, dataKey?.obj<Any>())
}

fun rdma_composer_endReusableGroup() {
    rdmaGetCurrentComposer()?.endReusableGroup()
}

fun rdma_composer_skipCurrentGroup() {
    rdmaGetCurrentComposer()?.skipCurrentGroup()
}

fun rdma_composer_skipToGroupEnd() {
    rdmaGetCurrentComposer()?.skipToGroupEnd()
}

fun rdma_composer_startDefaults() {
    rdmaGetCurrentComposer()?.startDefaults()
}

fun rdma_composer_endDefaults() {
    rdmaGetCurrentComposer()?.endDefaults()
}

fun rdma_composer_getDefaultsInvalid(): Boolean =
    rdmaGetCurrentComposer()?.defaultsInvalid ?: false

fun rdma_composer_shouldExecute(cond: Boolean, value: Int): Boolean =
    rdmaGetCurrentComposer()?.shouldExecute(cond, value) ?: false

fun rdma_composer_changed(key: COpaquePointer?): Boolean =
    rdmaGetCurrentComposer()?.changed(key?.obj<Any>()) ?: false

fun rdma_composer_rememberedValue(): COpaquePointer? =
    rdmaGetCurrentComposer()?.rememberedValue()?.handle()

fun rdma_composer_updateRememberedValue(value: COpaquePointer?) {
    rdmaGetCurrentComposer()?.updateRememberedValue(value?.obj<Any>())
}

// --------------------------------------------------------------------- state

/**
 * A state channel carrier: the plugin-side `MutableState` plus its value type
 * descriptor (docs/design/type_descriptors.md). The descriptor travels inside
 * the state handle (like Android's `hostValue(global, descRaw)`), so the C++
 * value transport re-wraps state proxies with their exact channel type and no
 * side registry is needed.
 */
class RdmaTypedState(val state: State<Any?>, val typeDesc: String)

// Both a [RdmaTypedState] and a raw `State` are addressable; a derived state is read-only.
@Suppress("UNCHECKED_CAST")
private fun stateOf(stateHandle: COpaquePointer): State<Any?>? =
    when (val v = stateHandle.obj<Any>()) {
        is RdmaTypedState -> v.state
        is State<*> -> v as State<Any?>
        else -> null
    }

/**
 * Creates a typed state channel. The caller owns the returned handle (disposed
 * by the state proxy); [initialValue] is only read. The descriptor is fixed at
 * channel creation (docs/design/type_descriptors.md).
 */
fun rdma_mutableStateOf(initialValue: COpaquePointer?, typeDesc: CPointer<ByteVar>?): COpaquePointer =
    rdmaCaptureError(initialValue ?: rdma_boxObject()) {
        val desc = rdmaToKString(typeDesc).ifEmpty { "kotlin.Any" }
        RdmaTypedState(mutableStateOf(initialValue?.obj<Any>()), desc).handle()
    }

/** A derived state over plugin block [blockId] (docs/internals/compose_protocol.md#derived-states). */
fun rdma_derivedStateOf(blockId: Long, typeDesc: CPointer<ByteVar>?): COpaquePointer? =
    rdmaCaptureError(null) {
        RdmaTypedState(RdmaDerivedStates.create(blockId), rdmaToKString(typeDesc)).handle()
    }

/** The type descriptor of a state handle created by [rdma_mutableStateOf]. */
fun rdma_stateTypeDesc(stateHandle: COpaquePointer): CPointer<ByteVar>? =
    rdmaStringToCStr((stateHandle.obj<Any>() as? RdmaTypedState)?.typeDesc ?: "")

fun rdma_stateGetValue(stateHandle: COpaquePointer): COpaquePointer? =
    rdmaCaptureError(null) { stateOf(stateHandle)?.value?.handle() }

fun rdma_stateSetValue(stateHandle: COpaquePointer, value: COpaquePointer?) {
    rdmaCaptureError(Unit) {
        (stateOf(stateHandle) as? MutableState<Any?>)?.value = value?.obj<Any>()
    }
}

fun rdma_sendSnapshotNotifications() = rdmaCaptureError(Unit) {
    Snapshot.sendApplyNotifications()
}

/**
 * Snapshot collections (`mutableStateListOf`/`mutableStateMapOf`,
 * docs/design/type_descriptors.md#state-semantics). The source handle is only
 * read (the caller keeps ownership) and its elements are copied into the
 * snapshot collection; the returned handle owns the snapshot collection.
 */
fun rdma_mutableStateListOf(sourceHandle: COpaquePointer?): COpaquePointer =
    rdmaCaptureError(rdma_boxObject()) {
        val list = mutableStateListOf<Any?>()
        sourceHandle?.let { list.addAll(it.obj<List<Any?>>()) }
        list.handle()
    }

fun rdma_mutableStateMapOf(sourceHandle: COpaquePointer?): COpaquePointer =
    rdmaCaptureError(rdma_boxObject()) {
        val map = mutableStateMapOf<Any?, Any?>()
        sourceHandle?.let { map.putAll(it.obj<Map<Any?, Any?>>()) }
        map.handle()
    }

// --------------------------------------------------------------------- scope

fun rdma_scopeUpdateScope(scopeHandle: COpaquePointer, blockId: Long) {
    rdmaCaptureError(Unit) { scopeHandle.obj<ScopeUpdateScope>().updateScope(ComposerScopeBlock(blockId)) }
}

// Recompose scopes tracked by plugin composable lambdas (field report #50, RdmaLambdaScopes).
fun rdma_composer_lambdaScope(): COpaquePointer? =
    rdmaCaptureError(null) { rdmaGetCurrentComposer()?.let { RdmaLambdaScopes.track(it) }?.handle() }

fun rdma_lambdaScopeInvalidate(scopeHandle: COpaquePointer) {
    rdmaCaptureError(Unit) { RdmaLambdaScopes.invalidate(scopeHandle.obj<RecomposeScope>()) }
}

// ------------------------------------------------------------------- effects

fun rdma_sideEffect(blockId: Long) {
    rdmaCaptureError(Unit) {
        // Hold the block until the effect has run (the registry frees a block nobody holds
        // at the end of the JS task); an abandoned composition releases it on finalization.
        val ref = RdmaBlockRef(blockId)
        rdmaGetCurrentComposer()?.recordSideEffect {
            RdmaComposeHost.nativeInvokeCallback(ref.id, emptyArray<Any?>())
            ref.release()
        }
    }
}

fun rdma_disposableEffect(keysHandle: COpaquePointer, blockId: Long): Boolean =
    rdmaCaptureError(false) {
        val keys = keysHandle.obj<Array<Any?>>()
        val composer = rdmaGetCurrentComposer() ?: return@rdmaCaptureError false
        var invalid = false
        for (key in keys) invalid = invalid || composer.changed(key)
        val observer = composer.cache(invalid) { RdmaDisposableEffectObserver(blockId) }
        observer.effectBlockId == blockId
    }

// --------------------------------------------------------------- registration

@EagerInitialization
private val _register = run {
    rdmaRegisterFunction("rdma_disposeStableRef", staticCFunction(::rdma_disposeStableRef))
    rdmaRegisterFunction("rdma_takeError", staticCFunction(::rdma_takeError))
    rdmaRegisterFunction("rdma_boxInt", staticCFunction(::rdma_boxInt))
    rdmaRegisterFunction("rdma_boxLong", staticCFunction(::rdma_boxLong))
    rdmaRegisterFunction("rdma_boxDouble", staticCFunction(::rdma_boxDouble))
    rdmaRegisterFunction("rdma_boxFloat", staticCFunction(::rdma_boxFloat))
    rdmaRegisterFunction("rdma_boxBoolean", staticCFunction(::rdma_boxBoolean))
    rdmaRegisterFunction("rdma_boxString", staticCFunction(::rdma_boxString))
    rdmaRegisterFunction("rdma_boxObject", staticCFunction(::rdma_boxObject))
    rdmaRegisterFunction("rdma_boxJsValueHolder", staticCFunction(::rdma_boxJsValueHolder))
    rdmaRegisterFunction("rdma_boxIdentityKey", staticCFunction(::rdma_boxIdentityKey))
    rdmaRegisterFunction("rdma_classifyValue", staticCFunction(::rdma_classifyValue))
    rdmaRegisterFunction("rdma_valueAsInt", staticCFunction(::rdma_valueAsInt))
    rdmaRegisterFunction("rdma_valueAsLong", staticCFunction(::rdma_valueAsLong))
    rdmaRegisterFunction("rdma_valueAsDouble", staticCFunction(::rdma_valueAsDouble))
    rdmaRegisterFunction("rdma_valueAsFloat", staticCFunction(::rdma_valueAsFloat))
    rdmaRegisterFunction("rdma_valueAsBoolean", staticCFunction(::rdma_valueAsBoolean))
    rdmaRegisterFunction("rdma_valueAsString", staticCFunction(::rdma_valueAsString))
    rdmaRegisterFunction("rdma_valueAsEnumName", staticCFunction(::rdma_valueAsEnumName))
    rdmaRegisterFunction("rdma_valueAsJsValueId", staticCFunction(::rdma_valueAsJsValueId))
    rdmaRegisterFunction("rdma_cloneHandle", staticCFunction(::rdma_cloneHandle))
    rdmaRegisterFunction("rdma_arraySize", staticCFunction(::rdma_arraySize))
    rdmaRegisterFunction("rdma_arrayGet", staticCFunction(::rdma_arrayGet))
    rdmaRegisterFunction("rdma_functionBlockId", staticCFunction(::rdma_functionBlockId))
    rdmaRegisterFunction("rdma_onComponentsChanged", staticCFunction(::rdma_onComponentsChanged))
    rdmaRegisterFunction("rdma_cancelSuspend", staticCFunction(::rdma_cancelSuspend))
    rdmaRegisterFunction("rdma_finishJsSuspend", staticCFunction(::rdma_finishJsSuspend))
    rdmaRegisterFunction("rdma_suspendException", staticCFunction(::rdma_suspendException))
    rdmaRegisterFunction("rdma_suspendCancellation", staticCFunction(::rdma_suspendCancellation))
    rdmaRegisterFunction("rdma_invokeFunction", staticCFunction(::rdma_invokeFunction))
    rdmaRegisterFunction("rdma_invokeComposableFunction", staticCFunction(::rdma_invokeComposableFunction))
    rdmaRegisterFunction("rdma_listSize", staticCFunction(::rdma_listSize))
    rdmaRegisterFunction("rdma_listGet", staticCFunction(::rdma_listGet))
    rdmaRegisterFunction("rdma_listSet", staticCFunction(::rdma_listSet))
    rdmaRegisterFunction("rdma_listAdd", staticCFunction(::rdma_listAdd))
    rdmaRegisterFunction("rdma_listRemoveAt", staticCFunction(::rdma_listRemoveAt))
    rdmaRegisterFunction("rdma_listClear", staticCFunction(::rdma_listClear))
    rdmaRegisterFunction("rdma_listAddAt", staticCFunction(::rdma_listAddAt))
    rdmaRegisterFunction("rdma_listRemoveValue", staticCFunction(::rdma_listRemoveValue))
    rdmaRegisterFunction("rdma_listRemoveRange", staticCFunction(::rdma_listRemoveRange))
    rdmaRegisterFunction("rdma_listContains", staticCFunction(::rdma_listContains))
    rdmaRegisterFunction("rdma_listIndexOf", staticCFunction(::rdma_listIndexOf))
    rdmaRegisterFunction("rdma_listLastIndexOf", staticCFunction(::rdma_listLastIndexOf))
    rdmaRegisterFunction("rdma_listIsEmpty", staticCFunction(::rdma_listIsEmpty))
    rdmaRegisterFunction("rdma_emptyList", staticCFunction(::rdma_emptyList))
    rdmaRegisterFunction("rdma_listCreate", staticCFunction(::rdma_listCreate))
    rdmaRegisterFunction("rdma_listSubList", staticCFunction(::rdma_listSubList))
    rdmaRegisterFunction("rdma_listToString", staticCFunction(::rdma_listToString))
    rdmaRegisterFunction("rdma_listEquals", staticCFunction(::rdma_listEquals))
    rdmaRegisterFunction("rdma_listHashCode", staticCFunction(::rdma_listHashCode))
    rdmaRegisterFunction("rdma_listAddAll", staticCFunction(::rdma_listAddAll))
    rdmaRegisterFunction("rdma_listAddAllAt", staticCFunction(::rdma_listAddAllAt))
    rdmaRegisterFunction("rdma_listRemoveAll", staticCFunction(::rdma_listRemoveAll))
    rdmaRegisterFunction("rdma_listRetainAll", staticCFunction(::rdma_listRetainAll))
    rdmaRegisterFunction("rdma_listContainsAll", staticCFunction(::rdma_listContainsAll))
    rdmaRegisterFunction("rdma_arrayCreate", staticCFunction(::rdma_arrayCreate))
    rdmaRegisterFunction("rdma_mapSize", staticCFunction(::rdma_mapSize))
    rdmaRegisterFunction("rdma_mapGet", staticCFunction(::rdma_mapGet))
    rdmaRegisterFunction("rdma_mapPut", staticCFunction(::rdma_mapPut))
    rdmaRegisterFunction("rdma_mapRemove", staticCFunction(::rdma_mapRemove))
    rdmaRegisterFunction("rdma_mapRemoveEntry", staticCFunction(::rdma_mapRemoveEntry))
    rdmaRegisterFunction("rdma_mapContainsValue", staticCFunction(::rdma_mapContainsValue))
    rdmaRegisterFunction("rdma_mapClear", staticCFunction(::rdma_mapClear))
    rdmaRegisterFunction("rdma_mapContainsKey", staticCFunction(::rdma_mapContainsKey))
    rdmaRegisterFunction("rdma_mapIsEmpty", staticCFunction(::rdma_mapIsEmpty))
    rdmaRegisterFunction("rdma_mapKeyAt", staticCFunction(::rdma_mapKeyAt))
    rdmaRegisterFunction("rdma_mapValueAt", staticCFunction(::rdma_mapValueAt))
    rdmaRegisterFunction("rdma_mapRemoveValue", staticCFunction(::rdma_mapRemoveValue))
    rdmaRegisterFunction("rdma_emptyMap", staticCFunction(::rdma_emptyMap))
    rdmaRegisterFunction("rdma_clearStringArena", staticCFunction(::rdma_clearStringArena))
    rdmaRegisterFunction("rdma_installSlot", staticCFunction(::rdma_installSlot))
    rdmaRegisterFunction("rdma_mapEntriesToList", staticCFunction(::rdma_mapEntriesToList))
    rdmaRegisterFunction("rdma_mapKeysToList", staticCFunction(::rdma_mapKeysToList))
    rdmaRegisterFunction("rdma_mapValuesToList", staticCFunction(::rdma_mapValuesToList))
    rdmaRegisterFunction("rdma_mapContainsEntry", staticCFunction(::rdma_mapContainsEntry))
    rdmaRegisterFunction("rdma_mapRemoveKV", staticCFunction(::rdma_mapRemoveKV))
    rdmaRegisterFunction("rdma_mapCreate", staticCFunction(::rdma_mapCreate))
    rdmaRegisterFunction("rdma_composer_startRestartGroup", staticCFunction(::rdma_composer_startRestartGroup))
    rdmaRegisterFunction("rdma_composer_endRestartGroup", staticCFunction(::rdma_composer_endRestartGroup))
    rdmaRegisterFunction("rdma_composer_startReplaceGroup", staticCFunction(::rdma_composer_startReplaceGroup))
    rdmaRegisterFunction("rdma_composer_endReplaceGroup", staticCFunction(::rdma_composer_endReplaceGroup))
    rdmaRegisterFunction("rdma_composer_startMovableGroup", staticCFunction(::rdma_composer_startMovableGroup))
    rdmaRegisterFunction("rdma_composer_endMovableGroup", staticCFunction(::rdma_composer_endMovableGroup))
    rdmaRegisterFunction("rdma_composer_startReusableGroup", staticCFunction(::rdma_composer_startReusableGroup))
    rdmaRegisterFunction("rdma_composer_endReusableGroup", staticCFunction(::rdma_composer_endReusableGroup))
    rdmaRegisterFunction("rdma_composer_skipCurrentGroup", staticCFunction(::rdma_composer_skipCurrentGroup))
    rdmaRegisterFunction("rdma_composer_skipToGroupEnd", staticCFunction(::rdma_composer_skipToGroupEnd))
    rdmaRegisterFunction("rdma_composer_startDefaults", staticCFunction(::rdma_composer_startDefaults))
    rdmaRegisterFunction("rdma_composer_endDefaults", staticCFunction(::rdma_composer_endDefaults))
    rdmaRegisterFunction("rdma_composer_getDefaultsInvalid", staticCFunction(::rdma_composer_getDefaultsInvalid))
    rdmaRegisterFunction("rdma_composer_shouldExecute", staticCFunction(::rdma_composer_shouldExecute))
    rdmaRegisterFunction("rdma_composer_changed", staticCFunction(::rdma_composer_changed))
    rdmaRegisterFunction("rdma_composer_rememberedValue", staticCFunction(::rdma_composer_rememberedValue))
    rdmaRegisterFunction("rdma_composer_updateRememberedValue", staticCFunction(::rdma_composer_updateRememberedValue))
    rdmaRegisterFunction("rdma_mutableStateOf", staticCFunction(::rdma_mutableStateOf))
    rdmaRegisterFunction("rdma_derivedStateOf", staticCFunction(::rdma_derivedStateOf))
    rdmaRegisterFunction("rdma_stateTypeDesc", staticCFunction(::rdma_stateTypeDesc))
    rdmaRegisterFunction("rdma_stateGetValue", staticCFunction(::rdma_stateGetValue))
    rdmaRegisterFunction("rdma_stateSetValue", staticCFunction(::rdma_stateSetValue))
    rdmaRegisterFunction("rdma_sendSnapshotNotifications", staticCFunction(::rdma_sendSnapshotNotifications))
    rdmaRegisterFunction("rdma_mutableStateListOf", staticCFunction(::rdma_mutableStateListOf))
    rdmaRegisterFunction("rdma_mutableStateMapOf", staticCFunction(::rdma_mutableStateMapOf))
    rdmaRegisterFunction("rdma_scopeUpdateScope", staticCFunction(::rdma_scopeUpdateScope))
    rdmaRegisterFunction("rdma_composer_lambdaScope", staticCFunction(::rdma_composer_lambdaScope))
    rdmaRegisterFunction("rdma_lambdaScopeInvalidate", staticCFunction(::rdma_lambdaScopeInvalidate))
    rdmaRegisterFunction("rdma_sideEffect", staticCFunction(::rdma_sideEffect))
    rdmaRegisterFunction("rdma_disposableEffect", staticCFunction(::rdma_disposableEffect))
    rdmaRegisterFunction("rdma_dispatchUncaught", staticCFunction(::rdma_dispatchUncaught))
    Unit
}
