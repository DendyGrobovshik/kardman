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
package io.github.dendygrobovshik.kardman.store

import io.github.dendygrobovshik.kardman.types.Changelog
import io.github.dendygrobovshik.kardman.types.ChangelogChange
import io.github.dendygrobovshik.kardman.types.ChangelogChangeKind
import io.github.dendygrobovshik.kardman.types.ChangelogEntry
import io.github.dendygrobovshik.kardman.types.PolyfillIndex
import io.github.dendygrobovshik.kardman.types.PolyfillRef
import io.github.dendygrobovshik.kardman.types.PluginRelease
import io.github.dendygrobovshik.kardman.types.PluginState
import io.github.dendygrobovshik.kardman.types.RdmaPluginContract
import io.github.dendygrobovshik.kardman.types.ResyncRequest
import io.github.dendygrobovshik.kardman.types.ResyncStatus
import io.github.dendygrobovshik.kardman.types.UpdateSeverity
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals

class RdmaStoreTest {

    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private fun release(pluginId: String, version: Int, minHost: Int, usedSymbols: List<String>) =
        PluginRelease(
            RdmaPluginContract(
                pluginId = pluginId,
                version = version,
                minHost = minHost,
                moduleDeps = listOf("internal", "user_alice"),
                usedSymbols = usedSymbols,
            ),
            "hash-$pluginId-$version",
        )

    @Test
    fun `a reverse polyfill receives a forward dependency absent from the native host`() {
        val store = RdmaStore(Changelog(h = 3, entries = listOf(
            ChangelogEntry(1, now.toString(), "user_alice", listOf(ChangelogChange("a.old", ChangelogChangeKind.ADD, "old"))),
            ChangelogEntry(2, now.toString(), "user_alice", listOf(ChangelogChange("a.old", ChangelogChangeKind.REMOVE))),
            ChangelogEntry(4, now.toString(), "new_module", listOf(ChangelogChange("b.new", ChangelogChangeKind.ADD, "new"))),
        )))
        store.registerRelease(release("alice:counter", 1, 0, listOf("a.old")))
        val root = PolyfillRef("root", 2, listOf("a.old"), dependencies = listOf("b.new"))
        val reverse = mapOf("user_alice" to mapOf("" to listOf(root)))
        store.setPolyfillIndex(PolyfillIndex(r = reverse))
        val request = ResyncRequest("alice:counter", 1, 0, hostVersion = 3)
        assertEquals(ResyncStatus.REFUSED, store.resync(request, now).status)
        store.setPolyfillIndex(PolyfillIndex(r = reverse,
            f = mapOf("new_module" to mapOf("3" to mapOf("" to PolyfillRef("forward", 4))))))
        assertEquals(listOf("forward", "root"), store.resync(request, now).polyfills)
    }

    @Test
    fun `R dependencies removed later are resolved transitively and stay live`() {
        val store = RdmaStore(Changelog(h = 3, entries = listOf(
            ChangelogEntry(1, now.toString(), "user_alice", listOf(
                ChangelogChange("a.old", ChangelogChangeKind.ADD, "old"),
                ChangelogChange("a.dependency", ChangelogChangeKind.ADD, "dependency"),
            )),
            ChangelogEntry(2, now.toString(), "user_alice", listOf(ChangelogChange("a.old", ChangelogChangeKind.REMOVE))),
            ChangelogEntry(3, now.toString(), "user_alice", listOf(ChangelogChange("a.dependency", ChangelogChangeKind.REMOVE))),
        )))
        store.registerRelease(release("alice:counter", 1, 0, listOf("a.old")))
        val root = PolyfillRef("root", 2, listOf("a.old"), dependencies = listOf("a.dependency"))
        val dependency = PolyfillRef("dependency", 3, listOf("a.dependency"))
        store.setPolyfillIndex(PolyfillIndex(r = mapOf("user_alice" to mapOf("" to listOf(root, dependency)))))
        val oldHost = ResyncRequest("alice:counter", 1, 0, hostVersion = 2)
        assertEquals(listOf("root"), store.resync(oldHost, now).polyfills)
        store.resync(oldHost, now.plusSeconds(89L * 86400))
        val newHost = oldHost.copy(hostVersion = 3)
        assertEquals(listOf("dependency", "root"), store.resync(newHost, now.plusSeconds(91L * 86400)).polyfills)

        store.setPolyfillIndex(PolyfillIndex(r = mapOf("user_alice" to mapOf("" to listOf(root)))))
        val refused = store.resync(newHost, now.plusSeconds(91L * 86400))
        assertEquals(PluginState.BROKEN, refused.state)
        assertEquals(ResyncStatus.REFUSED, refused.status)
        assertEquals(emptyList(), refused.polyfills)
    }

    @Test
    fun `resync updates to the newest compatible version`() {
        val store = RdmaStore()
        store.registerRelease(release("alice:counter", 1, 0, listOf("a.ok")))
        store.registerRelease(release("alice:counter", 2, 0, listOf("a.ok")))

        val response = store.resync(ResyncRequest("alice:counter", 1, 0, hostVersion = 10), now)
        assertEquals(ResyncStatus.UPDATE, response.status)
        assertEquals(2, response.targetVersion)
        assertEquals("hash-alice:counter-2", response.bundleHash)
        assertEquals(UpdateSeverity.NONE, response.severity)
    }

    @Test
    fun `resync returns current when up to date`() {
        val store = RdmaStore()
        store.registerRelease(release("alice:counter", 2, 0, listOf("a.ok")))
        val response = store.resync(ResyncRequest("alice:counter", 2, 0, hostVersion = 10), now)
        assertEquals(ResyncStatus.CURRENT, response.status)
        assertEquals(2, response.targetVersion)
    }

    @Test
    fun `resync is unavailable when no release fits the host`() {
        val store = RdmaStore()
        store.registerRelease(release("alice:counter", 2, 5, listOf("a.ok")))
        val response = store.resync(ResyncRequest("alice:counter", 1, 0, hostVersion = 3), now)
        assertEquals(ResyncStatus.UNAVAILABLE, response.status)
    }

    @Test
    fun `resync replaces a broken installation with a healthy release`() {
        val store = RdmaStore()
        store.setChangelog(
            Changelog(
                h = 2,
                entries = listOf(
                    ChangelogEntry(1, "2025-01-01T00:00:00Z", "user_alice", listOf(
                        ChangelogChange("a.old", ChangelogChangeKind.ADD, "h"),
                    )),
                    ChangelogEntry(2, "2025-01-02T00:00:00Z", "user_alice", listOf(
                        ChangelogChange("a.old", ChangelogChangeKind.REMOVE),
                    )),
                ),
            ),
        )
        store.registerRelease(release("alice:counter", 1, 0, listOf("a.old")))
        store.registerRelease(release("alice:counter", 2, 0, listOf("a.ok")))

        // now (2026-01-01) is > 90 days after removal (2025-01-02) and usage is 0 -> R dropped -> BROKEN.
        val response = store.resync(ResyncRequest("alice:counter", 1, 0, hostVersion = 10), now)
        assertEquals(PluginState.BROKEN, response.state)
        assertEquals(ResyncStatus.UPDATE, response.status)
        assertEquals(2, response.targetVersion)
        assertEquals(UpdateSeverity.MANDATORY, response.severity)
        assertEquals(emptyList(), response.polyfills)
    }

    @Test
    fun `the update from an at-risk installation takes the target dependencies`() {
        val store = RdmaStore()
        store.setChangelog(
            Changelog(
                h = 2,
                entries = listOf(
                    ChangelogEntry(1, "2026-01-01T00:00:00Z", "user_alice", listOf(
                        ChangelogChange("a.old", ChangelogChangeKind.ADD, "h"),
                    )),
                    ChangelogEntry(2, "2026-01-02T00:00:00Z", "user_alice", listOf(
                        ChangelogChange("a.old", ChangelogChangeKind.REMOVE),
                    )),
                ),
            ),
        )
        store.registerRelease(release("alice:counter", 1, 0, listOf("a.old")))
        store.registerRelease(release("alice:counter", 2, 0, listOf("a.ok")))
        store.setPolyfillIndex(
            PolyfillIndex(
                r = mapOf("user_alice" to mapOf("" to listOf(PolyfillRef("r-hash", 2, listOf("a.old"))))),
            ),
        )

        // The installed version is at risk. Its replacement stopped using the removed symbol.
        val response = store.resync(ResyncRequest("alice:counter", 1, 0, hostVersion = 10), now)
        assertEquals(PluginState.AT_RISK, response.state)
        assertEquals(UpdateSeverity.MANDATORY, response.severity)
        assertEquals(ResyncStatus.UPDATE, response.status)
        assertEquals(emptyList(), response.polyfills)
    }

    @Test
    fun `new and current installations both receive only the R that restores their symbols`() {
        val store = RdmaStore(Changelog(h = 2, entries = listOf(
            ChangelogEntry(1, now.toString(), "user_alice", listOf(
                ChangelogChange("a.old", ChangelogChangeKind.ADD, "before"),
                ChangelogChange("a.old.extra", ChangelogChangeKind.ADD, "before"),
            )),
            ChangelogEntry(2, now.toString(), "user_alice", listOf(
                ChangelogChange("a.old", ChangelogChangeKind.REMOVE),
                ChangelogChange("a.old.extra", ChangelogChangeKind.REMOVE),
            )),
        )))
        val plugin = release("p", 1, 1, listOf("a.old"))
        store.registerRelease(plugin)
        val needed = PolyfillRef("needed", 2, listOf("a.old"))
        val unrelated = PolyfillRef("unrelated", 2, listOf("a.old.extra"))
        fun publish(refs: List<PolyfillRef>) {
            store.setPolyfillIndex(PolyfillIndex(r = mapOf("user_alice" to mapOf("" to refs))))
        }
        publish(listOf(unrelated, needed))
        for (version in 0..1) {
            val r = store.resync(ResyncRequest("p", version, 1, hostVersion = 2), now)
            assertEquals(if (version == 0) ResyncStatus.UPDATE else ResyncStatus.CURRENT, r.status)
            assertEquals(listOf("needed"), r.polyfills)
        }
        val native = store.resync(ResyncRequest("p", 1, 1, hostVersion = 1), now)
        assertEquals(ResyncStatus.CURRENT, native.status)
        assertEquals(emptyList(), native.polyfills)
        publish(listOf(unrelated))
        assertEquals(ResyncStatus.UNAVAILABLE, store.resync(ResyncRequest("p", 0, 0, 2), now).status)
        assertEquals(ResyncStatus.REFUSED, store.resync(ResyncRequest("p", 1, 1, 2), now).status)
        // Another release in the same generation remains selectable.
        store.registerRelease(release("p", 2, 1, listOf("a.old.extra")))
        assertEquals(listOf("unrelated"), store.resync(ResyncRequest("p", 0, 0, 2), now).polyfills)
    }

    @Test
    fun `host receives forward patches even without plugin releases and only for its H and G`() {
        val store = RdmaStore(Changelog(h = 1, entries = listOf(
            ChangelogEntry(1, now.toString(), "kernel", listOf(ChangelogChange("k.current", ChangelogChangeKind.ADD, "h1"))),
            ChangelogEntry(3, now.toString(), "new-module", listOf(ChangelogChange("n.extra", ChangelogChangeKind.ADD, "h3"))),
        )))
        fun publish(hash: String) = store.setPolyfillIndex(PolyfillIndex(f = mapOf(
            "kernel" to mapOf("1" to mapOf("g1" to PolyfillRef(hash, 4), "g2" to PolyfillRef("other-generation", 4))),
            "catalog" to mapOf("2" to mapOf("g1" to PolyfillRef("other-host", 4))),
            "new-module" to mapOf("1" to mapOf("g1" to PolyfillRef("new-module-f", 4))),
        )))
        val host = ResyncRequest(hostVersion = 1, hostGeneration = "g1")
        publish("hotfix")
        assertEquals(mapOf("kernel" to "hotfix"), store.resync(host).forward)
        val unavailablePlugin = store.resync(host.copy(pluginId = "unknown"))
        assertEquals(ResyncStatus.UNAVAILABLE, unavailablePlugin.status)
        assertEquals(mapOf("kernel" to "hotfix"), unavailablePlugin.forward)
        publish("native-reset")
        assertEquals(mapOf("kernel" to "native-reset"), store.resync(host).forward)
        assertEquals(emptyMap(), store.resync(host.copy(hostGeneration = "")).forward)
        assertEquals(emptyMap(), store.resync(host.copy(hostModules = emptyList())).forward)
        store.registerRelease(PluginRelease(RdmaPluginContract("p", 1, 3, "g1", 1,
            listOf("new-module"), listOf("n.extra")), "p-bundle"))
        val plugin = store.resync(host.copy(pluginId = "p", hostModules = listOf("kernel")))
        assertEquals(mapOf("kernel" to "native-reset", "new-module" to "new-module-f"), plugin.forward)
        assertEquals(listOf("new-module-f"), plugin.polyfills)
        store.registerRelease(PluginRelease(RdmaPluginContract("needs-native", 1, 1, "g1", 1,
            listOf("kernel"), listOf("k.current")), "native-plugin"))
        val omitted = store.resync(host.copy(pluginId = "needs-native", hostModules = emptyList()))
        assertEquals(ResyncStatus.UNAVAILABLE, omitted.status)
    }
}
