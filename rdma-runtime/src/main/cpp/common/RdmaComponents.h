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
#include <string>

namespace facebook::rdma {

// The Hermes thread stages registrations until the entire evaluation succeeds. A plugin can
// declare an empty set. Lookups from the UI see only the last committed registrations.
void rdmaBeginComponentUpdate();
void rdmaBeginComponentBundle();
void rdmaFinishComponentUpdate(bool success);
void rdmaInstallComponentFunctions(jsi::Runtime& rt, jsi::Object& rdma);
int64_t rdmaComponentBlock(const std::string& name);
bool rdmaCheckComponentArity(int64_t blockId, size_t expected, size_t supplied);

// Implemented by each Compose host. Called once per committed update on the Hermes thread.
void rdmaNotifyComponentsChanged();

} // namespace facebook::rdma
