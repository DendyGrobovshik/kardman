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
#include "RdmaException.h"
#include "RdmaRendezvous.h"
#include "RdmaRuntime.h"
#include <functional>
#include <mutex>
#include <unordered_map>

namespace facebook::rdma {
// Positive completion ids belong to JS callers; negative ids to native callers.
// Only native continuations live here. No jsi::Value is retained across threads.
using NativeSuspendCompletion = std::function<void(jsi::Runtime*, const jsi::Value&, const RdmaExceptionInfo*, bool)>;
struct NativeSuspendCalls {
    std::mutex mutex;
    int64_t next = -1;
    std::unordered_map<int64_t, NativeSuspendCompletion> pending;
};
inline NativeSuspendCalls& nativeSuspendCalls() { static NativeSuspendCalls calls; return calls; }
inline int64_t rdmaRegisterNativeSuspend(NativeSuspendCompletion completion) {
    auto& calls = nativeSuspendCalls();
    std::lock_guard<std::mutex> lock(calls.mutex);
    auto id = calls.next--;
    calls.pending.emplace(id, std::move(completion));
    return id;
}
inline bool rdmaNativeSuspendActive(int64_t id) {
    auto& calls = nativeSuspendCalls();
    std::lock_guard<std::mutex> lock(calls.mutex);
    return calls.pending.count(id) != 0;
}
inline NativeSuspendCompletion rdmaTakeNativeSuspend(int64_t id) {
    auto& calls = nativeSuspendCalls();
    std::lock_guard<std::mutex> lock(calls.mutex);
    auto entry = calls.pending.find(id);
    if (entry == calls.pending.end()) return {};
    auto completion = std::move(entry->second);
    calls.pending.erase(entry);
    return completion;
}
inline void rdmaFailNativeSuspend(int64_t id, jsi::Runtime* rt, const RdmaExceptionInfo& error) {
    if (auto completion = rdmaTakeNativeSuspend(id)) completion(rt, jsi::Value::undefined(), &error, false);
}
inline void rdmaCancelJsSuspend(jsi::Runtime& rt, int64_t id) {
    auto host = rt.global().getPropertyAsObject(rt, "RDMA");
    auto cancel = host.getProperty(rt, "cancelJsSuspend");
    if (cancel.isObject() && cancel.asObject(rt).isFunction(rt))
        cancel.asObject(rt).asFunction(rt).call(rt, static_cast<double>(id));
}
inline void rdmaCancelNativeSuspendCall(int64_t id) {
    if (!rdmaTakeNativeSuspend(id)) return;
    rdmaPostJs([id] { if (auto rt = getRdmaRuntime()) rdmaCancelJsSuspend(*rt, id); });
}
} // namespace facebook::rdma
