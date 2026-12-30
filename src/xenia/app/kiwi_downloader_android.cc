// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

#include "xenia/app/kiwi_downloader.h"

#include <jni.h>

#include <atomic>

namespace xe {
namespace app {

namespace {

JavaVM* java_vm = nullptr;
jclass host_class = nullptr;
jmethodID host_download = nullptr;
// The above don't change once this is set.
std::atomic<bool> host_ready{false};

}  // namespace

bool KiwiDownload(const std::string& url, std::vector<uint8_t>& out) {
  out.clear();
  if (!host_ready.load(std::memory_order_acquire)) {
    return false;
  }
  // The emulator's own threads aren't known to the Java VM.
  JNIEnv* env = nullptr;
  bool attached = false;
  if (java_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) !=
      JNI_OK) {
    if (java_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
      return false;
    }
    attached = true;
  }
  bool downloaded = false;
  if (jstring url_string = env->NewStringUTF(url.c_str())) {
    const auto data = static_cast<jbyteArray>(
        env->CallStaticObjectMethod(host_class, host_download, url_string));
    if (!env->ExceptionCheck() && data) {
      out.resize(size_t(env->GetArrayLength(data)));
      env->GetByteArrayRegion(data, 0, jsize(out.size()),
                              reinterpret_cast<jbyte*>(out.data()));
      env->DeleteLocalRef(data);
      downloaded = true;
    }
    env->DeleteLocalRef(url_string);
  }
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    downloaded = false;
  }
  if (attached) {
    java_vm->DetachCurrentThread();
  }
  return downloaded;
}

}  // namespace app
}  // namespace xe

extern "C" JNIEXPORT void JNICALL
Java_jp_xenia_emulator_EmulatorActivity_nativeSetDownloadHost(JNIEnv* env,
                                                              jclass clazz) {
  using namespace xe::app;
  if (host_ready.load(std::memory_order_acquire)) {
    return;
  }
  host_download = env->GetStaticMethodID(clazz, "onNativeDownload",
                                         "(Ljava/lang/String;)[B");
  if (!host_download || env->GetJavaVM(&java_vm) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  host_class = static_cast<jclass>(env->NewGlobalRef(clazz));
  host_ready.store(host_class != nullptr, std::memory_order_release);
}
