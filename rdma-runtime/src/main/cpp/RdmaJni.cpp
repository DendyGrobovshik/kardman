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
#include <vector>
#include "RdmaSignature.h"
#include <jni.h>
#include <mutex>
#include <string>
#include <android/log.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <jsi/jsi.h>
#include <fstream>
#include <iterator>

#include "RdmaRendezvous.h"
#include "RdmaCompose.h"
#include "RdmaRuntime.h"
#include "RdmaTrace.h"

#define LOG_TAG "RdmaJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

static JavaVM* g_jvm = nullptr;
static AAssetManager* g_assetMgr = nullptr;
static jobject g_assetManagerRef = nullptr;
static std::once_flag g_runtimeStarted;

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeInit(JNIEnv* env, jclass, jobject assetManager) {
    std::call_once(g_runtimeStarted, [env, assetManager] {
        env->GetJavaVM(&g_jvm);
        // AAssetManager remains valid while its Java owner is retained.
        g_assetManagerRef = env->NewGlobalRef(assetManager);
        g_assetMgr = AAssetManager_fromJava(env, g_assetManagerRef);

        // FindClass for the app's JNI caches uses the calling UI thread's classloader.
        facebook::rdma::initRdmaComposeJniCache(env);
        facebook::rdma::rdmaStart(g_jvm);
        LOGI("RDMA runtime starting (async)");
    });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeSetSpinWaitMicros(JNIEnv*, jclass, jint micros) {
    facebook::rdma::rdmaSetSpinWaitMicros((int)micros);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeIsReady(JNIEnv* env, jclass) {
    if (!facebook::rdma::rdmaIsReady()) return JNI_FALSE;
    facebook::rdma::RdmaExceptionInfo err;
    if (rdmaTakeEvalError(err)) {
        jthrowable ex = facebook::rdma::makeBundleLoadException(env, err);
        if (ex) {
            env->Throw(ex);
            env->DeleteLocalRef(ex);
        }
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeSetUncaughtExceptionHandler(
    JNIEnv* env, jclass, jobject handler) {
    using namespace facebook::rdma;
    if (g_uncaughtHandlerRef) env->DeleteGlobalRef(g_uncaughtHandlerRef);
    g_uncaughtHandlerRef = handler ? env->NewGlobalRef(handler) : nullptr;
    if (g_uncaughtHandlerRef) {
        jclass cls = env->GetObjectClass(g_uncaughtHandlerRef);
        g_uncaughtHandlerInvoke = env->GetMethodID(cls, "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        env->DeleteLocalRef(cls);
        rdmaSetUncaughtExceptionHandler(androidUncaughtHandler);
    } else {
        g_uncaughtHandlerInvoke = nullptr;
        rdmaSetUncaughtExceptionHandler(nullptr);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeContentVersion(JNIEnv* env, jclass) {
    return facebook::rdma::getContentVersion();
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeEvalAsset(JNIEnv* env, jclass, jstring assetPath) {
    if (!g_assetMgr) {
        LOGI("nativeEvalAsset: AssetManager not initialized");
        return;
    }
    const char* path = env->GetStringUTFChars(assetPath, nullptr);
    AAsset* asset = AAssetManager_open(g_assetMgr, path, AASSET_MODE_BUFFER);
    env->ReleaseStringUTFChars(assetPath, path);
    if (!asset) {
        LOGI("nativeEvalAsset: failed to open asset");
        return;
    }
    const void* data = AAsset_getBuffer(asset);
    off_t length = AAsset_getLength(asset);
    std::string code;
    if (data && length > 0) {
        code.assign(static_cast<const char*>(data), static_cast<size_t>(length));
    } else if (length > 0) {
        code.resize(static_cast<size_t>(length));
        int read = AAsset_read(asset, &code[0], static_cast<size_t>(length));
        if (read != length) {
            code.clear();
        }
    }
    AAsset_close(asset);

    if (!code.empty()) {
        // Async: enqueue the eval on the Hermes thread. `rdmaIsReady()` becomes
        // true only after all enqueued evals finish.
        facebook::rdma::rdmaEvalAsset(code);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeEvalFile(JNIEnv* env, jclass, jstring filePath) {
    const char* path = env->GetStringUTFChars(filePath, nullptr);
    std::string pathStr(path);
    env->ReleaseStringUTFChars(filePath, path);
    // mmap the file (zero-copy) and evaluate it as bytecode on the Hermes thread.
    facebook::rdma::rdmaEvalFile(pathStr);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeEvalFiles(JNIEnv* env, jclass, jobjectArray filePaths) {
    std::vector<std::string> paths;
    jsize n = filePaths ? env->GetArrayLength(filePaths) : 0;
    for (jsize i = 0; i < n; i++) {
        auto js = (jstring)env->GetObjectArrayElement(filePaths, i);
        const char* path = env->GetStringUTFChars(js, nullptr);
        paths.emplace_back(path);
        env->ReleaseStringUTFChars(js, path);
        env->DeleteLocalRef(js);
    }
    facebook::rdma::rdmaEvalFiles(paths);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeVerifyEd25519(
    JNIEnv* env, jclass, jbyteArray message, jbyteArray signature, jbyteArray publicKey) {
    if (!message || !signature || !publicKey) return JNI_FALSE;
    if (env->GetArrayLength(signature) != 64 || env->GetArrayLength(publicKey) != 32) return JNI_FALSE;
    jsize len = env->GetArrayLength(message);
    std::vector<uint8_t> msg((size_t)len), sig(64), pub(32);
    if (len > 0) env->GetByteArrayRegion(message, 0, len, reinterpret_cast<jbyte*>(msg.data()));
    env->GetByteArrayRegion(signature, 0, 64, reinterpret_cast<jbyte*>(sig.data()));
    env->GetByteArrayRegion(publicKey, 0, 32, reinterpret_cast<jbyte*>(pub.data()));
    return facebook::rdma::rdmaVerifyEd25519(msg.data(), msg.size(), sig.data(), pub.data()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaBridge_nativeEvalBytes(JNIEnv* env, jclass, jbyteArray bytes) {
    if (bytes == nullptr) return;
    jsize length = env->GetArrayLength(bytes);
    if (length <= 0) return;
    std::string code;
    code.resize(static_cast<size_t>(length));
    env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(&code[0]));
    facebook::rdma::rdmaEvalAsset(code);
}

// Recomposition tracer (RdmaDiagnostics; docs/guide/threads_and_performance.md#recomposition-tracer).
extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaDiagnostics_nativeSetTracing(JNIEnv*, jobject, jboolean enabled) {
    facebook::rdma::rdmaTraceSetEnabled(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaDiagnostics_nativeScopeEvent(
    JNIEnv* env, jobject, jint kind, jlong scope, jlong value, jstring desc) {
    if (!desc) {
        facebook::rdma::rdmaTraceScopeEvent(kind, scope, value, nullptr);
        return;
    }
    const char* chars = env->GetStringUTFChars(desc, nullptr);
    facebook::rdma::rdmaTraceScopeEvent(kind, scope, value, chars);
    env->ReleaseStringUTFChars(desc, chars);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_dendygrobovshik_kardman_runtime_RdmaDiagnostics_nativeReport(JNIEnv* env, jobject) {
    return env->NewStringUTF(facebook::rdma::rdmaTraceReport().c_str());
}
