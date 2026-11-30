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

// JSI exposes only the arguments supplied by this particular guest. Older bytecode
// can end before a trailing default added by the host. JS treats that slot as undefined.
class RdmaHostArgs {
public:
    RdmaHostArgs(jsi::Runtime& rt, const jsi::Value* values, size_t count, size_t required)
        : values_(values), count_(count) {
        if (count < required) throw jsi::JSError(rt, "RDMA call is missing a required argument");
    }

    const jsi::Value& operator[](size_t index) const {
        if (index < count_) return values_[index];
        static const jsi::Value undefined;
        return undefined;
    }

private:
    const jsi::Value* values_;
    size_t count_;
};
} // namespace facebook::rdma
