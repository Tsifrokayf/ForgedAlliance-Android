// scfa-re: Supreme Commander: Forged Alliance engine reconstruction.
// Copyright (c) 2025-2026 Draiget and contributors. SPDX-License-Identifier: AGPL-3.0-or-later
// Added in our engine implementation: platform/Power.h on SDL3. SDL_GetPowerInfo needs no SDL_Init; the
// build turns SDL's power subsystem on for it (cmake/deps/sdl3/CMakeLists.txt).

#include "platform/Power.h"

#include <SDL3/SDL_power.h>

#if SCFA_PLATFORM_ANDROID // game modes and thermal status
#include <chrono>

#include "platform/posix/AndroidActivity.h"
#include "scfa/core/utils/Logging.h"
#endif

namespace platform::power
{
  bool HasBattery() noexcept
  {
    switch (SDL_GetPowerInfo(nullptr, nullptr)) {
    case SDL_POWERSTATE_ON_BATTERY:
    case SDL_POWERSTATE_CHARGING:
    case SDL_POWERSTATE_CHARGED:
      return true;
    default:
      return false;
    }
  }

#if SCFA_PLATFORM_ANDROID // the game's mode is the system's to say (GameActivity.gameMode)
  bool SavesBattery() noexcept
  {
    using Clock = std::chrono::steady_clock;
    constexpr const char* kNames[] = {"none", "standard", "performance", "battery saver", "custom"}; // GameManager's
    constexpr jint kBatterySaver = 3;
    static Clock::time_point nextLook{};
    static jint mode = -1;
    const Clock::time_point now = Clock::now();
    if (now >= nextLook) {
      nextLook = now + std::chrono::seconds(1);
      jint asked = 0;
      (void)android::CallActivity(
        "gameMode", "()I", [&asked](JNIEnv* const env, const jobject activity, const jmethodID method) {
        asked = env->CallIntMethod(activity, method);
      }
      );
      if (asked != mode) {
        mode = asked;
        scfa::Logf("The phone's mode for this game: %s", mode >= 0 && mode < 5 ? kNames[mode] : "unknown");
      }
    }
    return mode == kBatterySaver;
  }

  int ThermalStatus() noexcept
  {
    jint status = -1;
    const bool read = android::CallActivity(
      "thermalStatus", "()I", [&status](JNIEnv* const env, const jobject activity, const jmethodID method) {
      status = env->CallIntMethod(activity, method);
    }
    );
    return read ? status : -1;
  }

  void ReportFrameTime(
    const float frameSeconds
  ) noexcept
  {
    using Clock = std::chrono::steady_clock;
    static Clock::time_point windowStart{};
    static int frames = 0;
    static float totalMs = 0.0f;

    const Clock::time_point now = Clock::now();
    if (windowStart.time_since_epoch().count() == 0) {
      windowStart = now;
      frames = 0;
      totalMs = 0.0f;
      return;
    }
    ++frames;
    if (frameSeconds > 0.0f && frameSeconds < 5.0f) {
      totalMs += frameSeconds * 1000.0f;
    }
    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - windowStart).count();
    if (elapsedMs >= 500 && frames > 0) {
      const jint fps = static_cast<jint>((frames * 1000.0) / static_cast<double>(elapsedMs) + 0.5);
      const jfloat avgMs = totalMs / static_cast<float>(frames);
      windowStart = now;
      frames = 0;
      totalMs = 0.0f;
      (void)android::CallActivity(
        "onEngineFps", "(IF)V",
        [fps, avgMs](JNIEnv* const env, const jobject activity, const jmethodID method) {
          env->CallVoidMethod(activity, method, fps, avgMs);
        }
      );
    }
  }

  bool IsHudOverlayEnabled() noexcept
  {
    bool enabled = true;
    (void)android::CallActivity(
      "isTelemetryEnabled", "()Z", [&enabled](JNIEnv* const env, const jobject activity, const jmethodID method) {
      enabled = env->CallBooleanMethod(activity, method) == JNI_TRUE;
    }
    );
    return enabled;
  }

  void SetHudOverlayEnabled(
    const bool enabled
  ) noexcept
  {
    const jboolean flag = enabled ? JNI_TRUE : JNI_FALSE;
    (void)android::CallActivity(
      "setTelemetryEnabled", "(Z)V", [flag](JNIEnv* const env, const jobject activity, const jmethodID method) {
      env->CallVoidMethod(activity, method, flag);
    }
    );
  }
#endif
} // namespace platform::power
