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
#include <jsi/jsi.h>
#include <hermes/hermes.h>
#include <string>
#include <memory>
#include <mutex>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <unistd.h>

#include "RdmaRuntime.h"
#include "RdmaComposeBridge.h"
#include "RdmaRendezvous.h"
#include "RdmaLog.h"

#define LOG_TAG "RdmaRuntime"

static std::unique_ptr<facebook::jsi::Runtime> g_runtime;

namespace {

// A `jsi::Buffer` that memory-maps a file. The mapping is released (munmap + close) when
// the buffer is destroyed, i.e. when the last `shared_ptr` drops — Hermes holds that
// `shared_ptr` via `BCProviderFromBuffer` for as long as the bytecode module is reachable.
class MmapBuffer final : public facebook::jsi::Buffer {
public:
    explicit MmapBuffer(const std::string& path) {
        fd_ = ::open(path.c_str(), O_RDONLY);
        if (fd_ < 0) return;
        struct stat st;
        if (::fstat(fd_, &st) != 0 || st.st_size <= 0) {
            ::close(fd_);
            fd_ = -1;
            return;
        }
        size_ = static_cast<size_t>(st.st_size);
        void* p = ::mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd_, 0);
        if (p == MAP_FAILED) {
            ::close(fd_);
            fd_ = -1;
            size_ = 0;
            return;
        }
        data_ = static_cast<const uint8_t*>(p);
    }

    ~MmapBuffer() override {
        if (data_ != nullptr) {
            ::munmap(const_cast<uint8_t*>(data_), size_);
        }
        if (fd_ >= 0) {
            ::close(fd_);
        }
    }

    size_t size() const override { return size_; }
    const uint8_t* data() const override { return data_; }
    bool ok() const { return data_ != nullptr; }

private:
    int fd_ = -1;
    const uint8_t* data_ = nullptr;
    size_t size_ = 0;
};

} // namespace

std::shared_ptr<const facebook::jsi::Buffer> mmapFileBuffer(const std::string& path) {
    auto buf = std::make_shared<MmapBuffer>(path);
    if (!buf->ok()) return nullptr;
    return buf;
}

facebook::jsi::Runtime* getRdmaRuntime() {
    return g_runtime.get();
}

static facebook::rdma::RdmaExceptionInfo g_evalError;
static std::mutex g_evalErrorMutex;

void rdmaSetEvalError(const facebook::rdma::RdmaExceptionInfo& info) {
    std::lock_guard<std::mutex> lk(g_evalErrorMutex);
    g_evalError = info;
}

bool rdmaTakeEvalError(facebook::rdma::RdmaExceptionInfo& out) {
    std::lock_guard<std::mutex> lk(g_evalErrorMutex);
    if (g_evalError.empty()) return false;
    out = std::move(g_evalError);
    g_evalError = facebook::rdma::RdmaExceptionInfo{};
    return true;
}

void initRdmaRuntime(facebook::rdma::HostContext ctx) {
    if (g_runtime) return; // already initialized

    g_runtime = facebook::hermes::makeHermesRuntime();

    // JSI-only install; platform caches were already initialized on the UI thread.
    facebook::rdma::installRdmaComposeBridge(*g_runtime, ctx);

    // Hermes doesn't have console, globalThis — provide stubs. `console.error` is
    // required by kotlinx-coroutines-js (its final-resort uncaught-exception path
    // calls console.error); without it an uncaught coroutine exception turns into
    // an "undefined is not a function" TypeError that hides the real cause.
    {
        auto& rt = *g_runtime;
        facebook::jsi::Object console(rt);
        auto makeLog = [&rt](const char* level) {
            return facebook::jsi::Function::createFromHostFunction(
                rt, facebook::jsi::PropNameID::forAscii(rt, level), 0,
                [level](facebook::jsi::Runtime& r, const facebook::jsi::Value&, const facebook::jsi::Value* args, size_t count) {
                    if (count > 0) {
                        if (args[0].isString()) {
                            LOGI("JS(%s): %s", level, args[0].getString(r).utf8(r).c_str());
                        } else if (args[0].isObject() && args[0].asObject(r).isFunction(r)) {
                            auto& irt = *(facebook::jsi::IRuntime*)&r;
                            auto result = args[0].asObject(r).asFunction(r).call(irt, nullptr, 0);
                            if (result.isString()) {
                                LOGI("JS(%s): %s", level, result.getString(r).utf8(r).c_str());
                            } else if (result.isNumber()) {
                                LOGI("JS(%s): %d", level, (int)result.getNumber());
                            }
                        }
                    }
                    return facebook::jsi::Value::undefined();
                });
        };
        console.setProperty(rt, "log", makeLog("log"));
        console.setProperty(rt, "warn", makeLog("warn"));
        console.setProperty(rt, "error", makeLog("error"));
        rt.global().setProperty(rt, "console", std::move(console));
        rt.global().setProperty(rt, "globalThis", rt.global());
    }

    // Provide a global `println` so inlined JS event bodies (e.g. `println("clicked")`)
    // emitted by the plugin transform have a callable symbol in Hermes.
    {
        auto& rt = *g_runtime;
        auto printlnFn = facebook::jsi::Function::createFromHostFunction(
            rt, facebook::jsi::PropNameID::forAscii(rt, "println"), 1,
            [](facebook::jsi::Runtime& r, const facebook::jsi::Value&, const facebook::jsi::Value* args, size_t count) {
                for (size_t i = 0; i < count; i++) {
                    if (args[i].isString()) {
                        LOGI("println: %s", args[i].getString(r).utf8(r).c_str());
                    } else if (args[i].isNumber()) {
                        LOGI("println: %d", (int)args[i].getNumber());
                    } else if (args[i].isBool()) {
                        LOGI("println: %s", args[i].getBool() ? "true" : "false");
                    }
                }
                return facebook::jsi::Value::undefined();
            });
        rt.global().setProperty(rt, "println", std::move(printlnFn));
    }

    // Global setTimeout/clearTimeout shims backing kotlinx-coroutines-js. On JS
    // (with no `window`/`process`/`navigator`, as in Hermes) `Dispatchers.Default`
    // and `Dispatchers.Main` are both `SetTimeoutDispatcher` — they dispatch and
    // resume `delay()` through the global `setTimeout`. A zero/negative timeout
    // defers onto the low-priority self-post queue (rdmaPostJsSelf), i.e. after any
    // in-flight blocking UI->JS compose work, so coroutine bodies launched by
    // LaunchedEffect/rememberCoroutineScope run after composition. A positive
    // timeout is a real timer on the Hermes-thread event loop (see
    // RdmaRendezvous.cpp); clearTimeout cancels it.
    {
        auto& rt = *g_runtime;
        auto setTimeoutFn = facebook::jsi::Function::createFromHostFunction(
            rt, facebook::jsi::PropNameID::forAscii(rt, "setTimeout"), 2,
            [](facebook::jsi::Runtime& r, const facebook::jsi::Value&, const facebook::jsi::Value* args, size_t count) -> facebook::jsi::Value {
                if (count < 1 || !args[0].isObject() || !args[0].asObject(r).isFunction(r)) {
                    return facebook::jsi::Value(0.0);
                }
                auto fn = std::make_shared<facebook::jsi::Function>(args[0].asObject(r).asFunction(r));
                const double ms = (count >= 2 && args[1].isNumber()) ? args[1].getNumber() : 0.0;
                if (ms <= 0) {
                    // Zero/negative timeout: defer to the low-priority queue (yield), never inline.
                    facebook::rdma::rdmaPostJsSelf([fn] {
                        facebook::jsi::Runtime* rt = getRdmaRuntime();
                        if (!rt) return;
                        try {
                            fn->call(*rt, nullptr, 0);
                        } catch (const facebook::jsi::JSError& e) {
                            // Fire-and-forget: nobody waits for a timer, so its error goes to
                            // the global uncaught-exception handler (runtime_rework §2.8).
                            facebook::rdma::rdmaUncaughtException(facebook::rdma::fromJSError(*rt, e), "");
                        }
                    });
                    return facebook::jsi::Value(0.0);
                }
                // Positive timeout: real timer. The handle is returned to JS (exact
                // below 2^53, which the monotonic counter never reaches).
                const int64_t handle = facebook::rdma::rdmaScheduleTimer(static_cast<int64_t>(ms), fn);
                return facebook::jsi::Value(static_cast<double>(handle));
            });
        rt.global().setProperty(rt, "setTimeout", std::move(setTimeoutFn));

        auto clearTimeoutFn = facebook::jsi::Function::createFromHostFunction(
            rt, facebook::jsi::PropNameID::forAscii(rt, "clearTimeout"), 1,
            [](facebook::jsi::Runtime&, const facebook::jsi::Value&, const facebook::jsi::Value* args, size_t count) -> facebook::jsi::Value {
                if (count >= 1 && args[0].isNumber()) {
                    facebook::rdma::rdmaCancelTimer(static_cast<int64_t>(args[0].getNumber()));
                }
                return facebook::jsi::Value::undefined();
            });
        rt.global().setProperty(rt, "clearTimeout", std::move(clearTimeoutFn));
    }

    // Disable dynamic code evaluation in the plugin scope (security).
    {
        auto& rt = *g_runtime;
        rt.global().setProperty(rt, "eval", facebook::jsi::Value::undefined());
        rt.global().setProperty(rt, "Function", facebook::jsi::Value::undefined());
    }

    LOGI("RDMA runtime initialized with bridge");
}

bool evalJavaScript(const std::string& code) {
    return evalJavaScript(std::make_shared<facebook::jsi::StringBuffer>(code), "<eval>");
}

bool evalJavaScript(const std::shared_ptr<const facebook::jsi::Buffer>& buffer, const std::string& sourceURL) {
    if (!g_runtime) {
        LOGW("evalJavaScript: runtime not initialized");
        return false;
    }

    try {
        auto prepared = g_runtime->prepareJavaScript(buffer, sourceURL);
        g_runtime->evaluatePreparedJavaScript(prepared);
        return true;
    } catch (const facebook::jsi::JSError& e) {
        facebook::rdma::RdmaExceptionInfo info = facebook::rdma::fromJSError(*g_runtime, e);
        LOGW("Bundle load error: %s\n%s", info.message.c_str(), info.stack.c_str());
        rdmaSetEvalError(info);
    } catch (const std::exception& e) {
        facebook::rdma::RdmaExceptionInfo info;
        info.originalExceptionType = "std::exception";
        info.message = e.what();
        LOGW("Bundle load exception: %s", e.what());
        rdmaSetEvalError(info);
    }
    return false;
}
