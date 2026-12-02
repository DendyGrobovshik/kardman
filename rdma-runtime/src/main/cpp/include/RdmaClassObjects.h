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
#include <functional>
#include <string>
namespace facebook::rdma {
using ClassShellFactory = std::function<void*(jsi::Runtime&, int64_t)>;
void rdmaRegisterClassShell(const std::string& fqn, ClassShellFactory factory);
void* rdmaMaterializeClass(jsi::Runtime& rt, const jsi::Value& value, const std::string& fqn);
jsi::Object rdmaUnwrapClass(jsi::Runtime& rt, int64_t blockId);
jsi::Function rdmaPrepareSlotFunction(jsi::Runtime& rt, const std::string& fqn, jsi::Function function);
}
