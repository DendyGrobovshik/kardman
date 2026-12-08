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
#include "RdmaClassObjects.h"
#include "RdmaBlocks.h"
#include <unordered_map>
#include <vector>
namespace facebook::rdma {
namespace {
std::unordered_map<std::string, ClassShellFactory> factories;
constexpr const char* typeProperty = "__rdmaClassType";
constexpr const char* instanceProperty = "__rdmaClassInstance";

// The retained dispatcher owns the JS object until its native holder is collected.
int64_t retainInstance(jsi::Runtime& rt, jsi::Object object) {
    auto instance = std::make_shared<jsi::Object>(std::move(object));
    auto dispatch = jsi::Function::createFromHostFunction(
        rt, jsi::PropNameID::forAscii(rt, "classMember"), 1,
        [instance](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) {
            const bool async = count > 1 && args[0].isNumber() && args[0].getNumber() < 0;
            const size_t memberIndex = async ? 1 : 0;
            if (count <= memberIndex || !args[memberIndex].isString()) throw jsi::JSError(r, "Missing class member name");
            const auto member = args[memberIndex].getString(r).utf8(r);
            auto function = instance->getProperty(r, member.c_str());
            if (!function.isObject() || !function.asObject(r).isFunction(r))
                throw jsi::JSError(r, "Missing replacement class member " + member);
            if (!async) return function.asObject(r).asFunction(r).callWithThis(r, *instance, args + 1, count - 1);
            std::vector<jsi::Value> argv;
            argv.emplace_back(args[0].getNumber());
            for (size_t i = 2; i < count; ++i) argv.emplace_back(r, args[i]);
            return function.asObject(r).asFunction(r).callWithThis(r, *instance, static_cast<const jsi::Value*>(argv.data()), argv.size());
        });
    dispatch.setProperty(rt, instanceProperty, jsi::Value(rt, *instance));
    return rdmaBlockRegisterRetained(std::make_shared<jsi::Function>(std::move(dispatch)));
}
}
void rdmaRegisterClassShell(const std::string& fqn, ClassShellFactory factory) {
    factories.insert_or_assign(fqn, std::move(factory));
}
void* rdmaMaterializeClass(jsi::Runtime& rt, const jsi::Value& value, const std::string& fqn) {
    if (!value.isObject()) throw jsi::JSError(rt, "Expected class " + fqn);
    auto object = value.asObject(rt);
    auto type = object.getProperty(rt, typeProperty);
    if (!type.isString() || type.getString(rt).utf8(rt) != fqn)
        throw jsi::JSError(rt, "Value is not a replacement instance of " + fqn);
    const auto factory = factories.find(fqn);
    if (factory == factories.end()) throw jsi::JSError(rt, "No native shell factory for " + fqn);
    const auto id = retainInstance(rt, std::move(object));
    try {
        auto shell = factory->second(rt, id);
        if (!shell) throw jsi::JSError(rt, "Failed to create native shell for " + fqn);
        return shell;
    } catch (...) {
        rdmaBlockRelease(id);
        throw;
    }
}
jsi::Object rdmaUnwrapClass(jsi::Runtime& rt, int64_t blockId) {
    auto function = rdmaBlockGet(blockId);
    if (!function) throw jsi::JSError(rt, "Replacement class instance has been released");
    return function->getProperty(rt, instanceProperty).asObject(rt);
}
jsi::Function rdmaPrepareSlotFunction(jsi::Runtime& rt, const std::string& fqn, jsi::Function function) {
    if (fqn.size() < 4 || fqn.compare(fqn.size() - 4, 4, "#new") != 0) return function;
    auto factory = std::make_shared<jsi::Function>(std::move(function));
    return jsi::Function::createFromHostFunction(
        rt, jsi::PropNameID::forAscii(rt, "classConstructor"), 0,
        [factory](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) {
            auto instance = factory->call(r, args, count);
            if (!instance.isObject()) throw jsi::JSError(r, "Class factory did not return an object");
            return jsi::Value(static_cast<double>(retainInstance(r, instance.asObject(r))));
        });
}
}
