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
#pragma once

#include <jsi/jsi.h>

namespace facebook::rdma {

// Package objects may be populated by several kernel modules and later by a hotfix.
inline jsi::Object rdmaPackageObject(jsi::Runtime& rt, const char* name) {
    auto global = rt.global();
    auto existing = global.getProperty(rt, name);
    if (!existing.isUndefined()) return existing.asObject(rt);
    jsi::Object package(rt);
    global.setProperty(rt, name, package);
    return package;
}

} // namespace facebook::rdma
