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
#include "RdmaBlocks.h"
#include <algorithm>
#include <memory>
#include <jsi/jsi.h>
#include <functional>
#include <vector>

namespace facebook::rdma {
// An execution-stack borrow, never a retained cross-runtime identity or GC root.
inline thread_local const jsi::Object* rdmaActiveComposerProxy = nullptr;
class RdmaComposerProxyScope {
    const jsi::Object* previous_;
public:
    explicit RdmaComposerProxyScope(const jsi::Object& proxy) : previous_(rdmaActiveComposerProxy) { rdmaActiveComposerProxy = &proxy; }
    ~RdmaComposerProxyScope() { rdmaActiveComposerProxy = previous_; }
    RdmaComposerProxyScope(const RdmaComposerProxyScope&) = delete;
    RdmaComposerProxyScope& operator=(const RdmaComposerProxyScope&) = delete;
};
inline bool rdmaIsComposable(const std::string& desc) { return desc.rfind("@composable:", 0) == 0; }
inline std::vector<std::string> rdmaContentDescs(const std::string& text) {
    std::vector<std::string> out;
    if (text.empty()) return out;
    size_t start = 0;
    while (true) { auto next = text.find(';', start); out.push_back(text.substr(start, next - start)); if (next == std::string::npos) break; start = next + 1; }
    return out;
}
inline std::string rdmaCallbackParams(std::string text) {
    std::replace(text.begin(), text.end(), ';', ','); return text;
}

// The package entry keeps the same ABI as native widgets, including block ids and
// omitted defaults. Only the installed implementation knows the hidden Compose ABI.
inline void rdmaInstallComposableEntries(jsi::Runtime& rt, jsi::Object& host,
    std::function<jsi::Object(jsi::Runtime&)> composer) {
    host.setProperty(rt, "blockFunction", jsi::Function::createFromHostFunction(rt,
        jsi::PropNameID::forAscii(rt, "blockFunction"), 1,
        [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 1 || !args[0].isNumber()) throw jsi::JSError(r, "Expected callback block id");
            auto fn = rdmaBlockGet(static_cast<int64_t>(args[0].asNumber()));
            if (!fn) throw jsi::JSError(r, "Callback block is no longer registered");
            return jsi::Value(r, *fn);
        }));
    host.setProperty(rt, "composableEntry", jsi::Function::createFromHostFunction(
        rt, jsi::PropNameID::forAscii(rt, "composableEntry"), 2,
        [composer](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 2 || !args[0].isObject() || !args[0].asObject(r).isFunction(r) || !args[1].isObject())
                throw jsi::JSError(r, "Invalid composable implementation");
            auto body = std::make_shared<jsi::Function>(args[0].asObject(r).asFunction(r));
            auto kindsValue = args[1].asObject(r).asArray(r);
            std::vector<int> kinds;
            for (size_t i = 0; i < kindsValue.size(r); ++i) kinds.push_back(static_cast<int>(kindsValue.getValueAtIndex(r, i).asNumber()));
            return jsi::Function::createFromHostFunction(r, jsi::PropNameID::forAscii(r, "composable"), kinds.size(),
                [body, kinds, composer](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                    auto block = [&r](const jsi::Value& value) -> jsi::Value {
                        if (value.isUndefined() || value.isNull()) return jsi::Value(r, value);
                        if (!value.isNumber()) throw jsi::JSError(r, "Expected a composable/callback block id");
                        auto fn = rdmaBlockGet(static_cast<int64_t>(value.asNumber()));
                        if (!fn) throw jsi::JSError(r, "Composable argument block is no longer registered");
                        return jsi::Value(r, *fn);
                    };
                    jsi::Array values(r, kinds.size());
                    for (size_t i = 0; i < kinds.size(); ++i) {
                        jsi::Value value = i < count ? jsi::Value(r, args[i]) : jsi::Value::undefined();
                        if (kinds[i] == 1) value = block(value);
                        else if (kinds[i] == 2 && !value.isUndefined() && !value.isNull()) {
                            value = r.global().getPropertyAsObject(r, "RDMA").getPropertyAsFunction(r, "composableCallbackList").call(r, value);
                        }
                        values.setValueAtIndex(r, i, std::move(value));
                    }
                    return body->call(r, values, composer(r));
                });
        }));
}
} // namespace facebook::rdma
