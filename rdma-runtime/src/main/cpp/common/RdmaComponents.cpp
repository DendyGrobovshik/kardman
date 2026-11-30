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
#include "RdmaComponents.h"
#include "RdmaBlocks.h"
#include "RdmaRendezvous.h"

#include <mutex>
#include <unordered_map>
#include <unordered_set>

namespace facebook::rdma {

namespace {
struct Registration {
    std::string owner;
    int64_t block;
};
using Entries = std::unordered_map<std::string, Registration>;

std::mutex liveMutex;
Entries live;

// Update state is accessed only by the Hermes thread.
bool updating = false;
std::unordered_map<std::string, Entries> pending;
std::unordered_set<std::string> bundleOwners;

void declare(const std::string& owner) {
    if (!updating || !bundleOwners.insert(owner).second) return;
    // Two versions of one plugin in the same batch: the last bundle owns the entire set.
    auto& entries = pending[owner];
    for (const auto& [name, entry] : entries) rdmaBlockRelease(entry.block);
    entries.clear();
}

void replace(Entries& entries, const std::string& name, Registration entry) {
    auto it = entries.find(name);
    if (it != entries.end()) rdmaBlockRelease(it->second.block);
    entries.insert_or_assign(name, std::move(entry));
}
} // namespace

void rdmaBeginComponentUpdate() {
    updating = true;
}

void rdmaBeginComponentBundle() {
    bundleOwners.clear();
}

void rdmaFinishComponentUpdate(bool success) {
    bool changed = false;
    if (success && !pending.empty()) {
        std::lock_guard<std::mutex> lock(liveMutex);
        for (auto it = live.begin(); it != live.end();) {
            if (pending.count(it->second.owner)) {
                rdmaBlockRelease(it->second.block);
                it = live.erase(it);
                changed = true;
            } else {
                ++it;
            }
        }
        for (auto& [owner, entries] : pending) {
            for (auto& [name, entry] : entries) {
                replace(live, name, std::move(entry));
                changed = true;
            }
        }
    } else {
        for (const auto& [owner, entries] : pending)
            for (const auto& [name, entry] : entries) rdmaBlockRelease(entry.block);
    }
    pending.clear();
    bundleOwners.clear();
    updating = false;
    if (changed) rdmaNotifyComponentsChanged();
}

int64_t rdmaComponentBlock(const std::string& name) {
    std::lock_guard<std::mutex> lock(liveMutex);
    auto it = live.find(name);
    return it == live.end() ? 0 : it->second.block;
}

bool rdmaCheckComponentArity(int64_t blockId, size_t expected, size_t supplied) {
    if (supplied == expected) return true;
    RdmaExceptionInfo error;
    error.originalExceptionType = "IllegalArgumentException";
    error.message = "RDMA component " + rdmaBlockComponentName(blockId) + " expects " +
        std::to_string(expected) + " argument(s), received " + std::to_string(supplied);
    rdmaUncaughtException(error, rdmaBlockPluginId(blockId));
    return false;
}

void rdmaInstallComponentFunctions(jsi::Runtime& rt, jsi::Object& rdma) {
    rdma.setProperty(rt, "declarePlugin", jsi::Function::createFromHostFunction(
        rt, jsi::PropNameID::forAscii(rt, "declarePlugin"), 1,
        [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) {
            if (!count || !args[0].isString()) throw jsi::JSError(r, "declarePlugin expects a plugin ID");
            declare(args[0].getString(r).utf8(r));
            return jsi::Value::undefined();
        }));
    rdma.setProperty(rt, "registerComponent", jsi::Function::createFromHostFunction(
        rt, jsi::PropNameID::forAscii(rt, "registerComponent"), 4,
        [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) {
            if (count < 3 || !args[0].isString() || !args[1].isString() ||
                !args[2].isObject() || !args[2].asObject(r).isFunction(r)) {
                throw jsi::JSError(r, "registerComponent(name, paramDescs, content, pluginId): bad arguments");
            }
            const auto name = args[0].getString(r).utf8(r);
            const auto slash = name.find('/');
            const auto owner = count > 3 && args[3].isString() ? args[3].getString(r).utf8(r)
                : (slash == std::string::npos ? "" : name.substr(0, slash));
            declare(owner);
            auto id = rdmaBlockRegisterComponent(r, args[2].asObject(r).asFunction(r), owner, name);
            rdmaBlockSetParamDescs(id, args[1].getString(r).utf8(r));
            if (updating) {
                replace(pending[owner], name, {owner, id});
            } else {
                {
                    std::lock_guard<std::mutex> lock(liveMutex);
                    replace(live, name, {owner, id});
                }
                rdmaNotifyComponentsChanged();
            }
            return jsi::Value::undefined();
        }));
}
} // namespace facebook::rdma
