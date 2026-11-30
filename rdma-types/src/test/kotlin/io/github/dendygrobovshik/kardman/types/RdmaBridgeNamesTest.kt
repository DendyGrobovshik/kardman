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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class RdmaBridgeNamesTest {
    @Test
    fun `distinct Kotlin packages have distinct JS globals`() {
        val packages = listOf("a.b_c", "a_b.c", "a.b.c", "aZub.c", "a.é", "a.Zx00e9", "")
        assertEquals(packages.size, packages.map(RdmaBridgeNames::packageObject).distinct().size)
        assertEquals("RDMA_com_shop_catalog", RdmaBridgeNames.packageObject("com.shop.catalog"))
    }

    @Test
    fun `synthetic operations cannot shadow a user function or each other`() {
        with(RdmaBridgeNames) {
            val generated = listOf(factory("Person"), widget("Person"), async("Person"),
                asyncMethod("User_Id", "next"), asyncMethod("User", "Id_next"),
                staticMember("User", "Id_next"), getter("User"), setter("User"),
                enumOrdinal("User"), enumValueOf("User"))
            assertEquals(generated.size, generated.distinct().size)
            for (key in generated) assertNotEquals(key, function(key))
            assertEquals("createPerson", function("createPerson"))
            assertNotEquals("__proto__", function("__proto__"))
            assertNotEquals(nativeId("a.b", "c"), nativeId("a", "b.c"))
        }
    }
}
