/**
 * @file        input/touch/touch_controls_android.cpp
 * @brief       On-screen gamepad for Android: SDL touch events in, ImGui out.
 *
 * @license     BSD 3-Clause License
 *              See LICENSE file in the project root for full license text.
 *
 * @remarks     The behaviour (captures, tap holds, double taps, swipe look, the
 *              move stick with its D-pad ring) follows touch_controls_ios.mm; the
 *              platform parts differ: fingers arrive as SDL_EVENT_FINGER_* and the
 *              controls are drawn on the foreground ImGui layer instead of as
 *              UIKit views. Both publish a TouchResolvedState through the shared
 *              TouchRuntimeModel.
 */

#include <rex/input/touch/touch_controls.h>
#include <rex/platform.h>

#if REX_PLATFORM_ANDROID

#include <algorithm>
#include <chrono>
#include <cmath>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include <SDL3/SDL.h>
#include <imgui.h>

#include <rex/cvar.h>
#include <rex/input/flags.h>
#include <rex/input/input.h>
#include <rex/input/touch/touch_input_resolver.h>
#include <rex/input/touch/touch_layout.h>
#include <rex/logging.h>
#include <rex/ui/imgui_dialog.h>
#include <rex/ui/imgui_drawer.h>
#include <rex/ui/window_sdl.h>

namespace rex::input::touch {
namespace {

// A button re-tapped while its previous tap is still being held for the guest
// is released for this long first, so the guest sees two presses.
constexpr double kButtonRetapReleaseGapSeconds = 0.012;

double Now() {
  using Clock = std::chrono::steady_clock;
  return std::chrono::duration<double>(Clock::now().time_since_epoch()).count();
}

float LookPointsPerFullScale() {
  return std::clamp(static_cast<float>(REXCVAR_GET(touch_look_points_per_full_scale)), 1.0f, 64.0f);
}
float LookVerticalScale() {
  return std::clamp(static_cast<float>(REXCVAR_GET(touch_look_vertical_scale)), 0.25f, 4.0f);
}
float LookHoldSeconds() {
  return std::clamp(static_cast<float>(REXCVAR_GET(touch_look_hold_seconds)), 0.016f, 0.25f);
}
float ButtonTapHoldSeconds() {
  return std::clamp(static_cast<float>(REXCVAR_GET(touch_button_tap_hold_seconds)), 0.016f, 0.25f);
}
float OpacityScale() {
  return std::clamp(static_cast<float>(REXCVAR_GET(touch_controls_opacity)), 0.1f, 1.0f);
}

TouchPoint SwipeLookVectorForDelta(TouchPoint delta, float look_scale) {
  return TouchSwipeLookVectorForDelta(delta, look_scale, LookPointsPerFullScale(),
                                      LookVerticalScale());
}

TouchPoint AnalogVectorForDelta(TouchPoint delta, double elapsed_seconds,
                                const TouchAnalogTuning& tuning) {
  const float safe_elapsed = std::clamp(static_cast<float>(elapsed_seconds), 1.0f / 240.0f, 0.25f);
  const float velocity_points_per_second = std::hypot(delta.x, delta.y) / safe_elapsed;
  const float velocity_full_scales_per_second =
      velocity_points_per_second / std::max(LookPointsPerFullScale(), 1.0f);
  return ApplyTouchAnalogTuningWithVelocity(SwipeLookVectorForDelta(delta, 1.0f), tuning,
                                            velocity_full_scales_per_second);
}

void BlendMaxMagnitude(TouchPoint vector, TouchPoint* accumulator) {
  if (std::abs(vector.x) > std::abs(accumulator->x)) accumulator->x = vector.x;
  if (std::abs(vector.y) > std::abs(accumulator->y)) accumulator->y = vector.y;
}

TouchAnalogOutput EffectiveDragOutput(const TouchControlDefinition& control) {
  if (control.drag_output != TouchAnalogOutput::kNone) return control.drag_output;
  if (control.enables_relative_look) return TouchAnalogOutput::kLook;
  if (control.type == TouchControlType::kLookSwipeZone) {
    return control.action == TouchAction::kMove ? TouchAnalogOutput::kMove
                                                : TouchAnalogOutput::kLook;
  }
  return TouchAnalogOutput::kNone;
}

bool IsDpadSubzone(TouchComboSubzone zone) {
  return zone == TouchComboSubzone::kDpadUp || zone == TouchComboSubzone::kDpadDown ||
         zone == TouchComboSubzone::kDpadLeft || zone == TouchComboSubzone::kDpadRight;
}

TouchRect ResolveControlFrame(const TouchControlDefinition& control, const TouchLayoutSpace& space) {
  TouchRect frame = control.normalized_frame;
  const float max_size = control.type == TouchControlType::kLookSwipeZone ? 1.0f : 0.98f;
  frame.width = std::clamp(frame.width, 0.05f, max_size);
  frame.height = std::clamp(frame.height, 0.05f, max_size);
  frame.x = std::clamp(frame.x, 0.0f, std::max(0.0f, 1.0f - frame.width));
  frame.y = std::clamp(frame.y, 0.0f, std::max(0.0f, 1.0f - frame.height));
  return ResolveTouchRect(frame, space);
}

ImU32 Rgba(uint32_t rgba, float alpha_scale = 1.0f) {
  const float alpha = std::clamp(float(rgba & 0xFF) * alpha_scale, 0.0f, 255.0f);
  return IM_COL32((rgba >> 24) & 0xFF, (rgba >> 16) & 0xFF, (rgba >> 8) & 0xFF, int(alpha));
}

struct Capture {
  SDL_FingerID finger = 0;
  size_t control_index = 0;
  TouchPoint anchor_point;
  TouchPoint current_point;
  double began_time = 0.0;
  double last_motion_time = 0.0;
  bool secondary_behavior_triggered = false;
  TouchComboSubzone combo_subzone = TouchComboSubzone::kNone;
};

TouchInputCapture ToInputCapture(const Capture& capture) {
  TouchInputCapture input;
  input.anchor_point = capture.anchor_point;
  input.current_point = capture.current_point;
  input.began_time = capture.began_time;
  input.secondary_behavior_triggered = capture.secondary_behavior_triggered;
  input.combo_subzone = capture.combo_subzone;
  return input;
}

class AndroidTouchOverlay final : public rex::ui::ImGuiDialog {
 public:
  AndroidTouchOverlay(rex::ui::ImGuiDrawer* drawer, TouchControlsHooks hooks)
      : rex::ui::ImGuiDialog(drawer), hooks_(std::move(hooks)) {
    SDL_AddEventWatch(&AndroidTouchOverlay::EventWatch, this);
    // Fingers drive the pad; SDL's mouse emulation of them would also click.
    SDL_SetHint(SDL_HINT_TOUCH_MOUSE_EVENTS, "0");
    GetTouchRuntimeModel().set_attached(true);
  }

  ~AndroidTouchOverlay() override {
    SDL_RemoveEventWatch(&AndroidTouchOverlay::EventWatch, this);
    GetTouchRuntimeModel().set_attached(false);
    TouchResolvedState neutral;
    GetTouchRuntimeModel().StoreResolvedState(neutral);
  }

  // Called by RemoveTouchControls; the drawer deletes the dialog.
  void Shutdown() { Close(); }

 protected:
  void OnDraw(ImGuiIO& io) override {
    std::lock_guard<std::mutex> lock(mutex_);
    screen_width_ = io.DisplaySize.x;
    screen_height_ = io.DisplaySize.y;
    UpdateVisibility();
    SyncLayout();
    PublishResolvedState();
    if (visible_) {
      DrawControls();
    }
  }

 private:
  static bool SDLCALL EventWatch(void* userdata, SDL_Event* event) {
    auto* self = static_cast<AndroidTouchOverlay*>(userdata);
    switch (event->type) {
      case SDL_EVENT_FINGER_DOWN:
        // "auto": the overlay comes back on a touch, whatever controller is built in.
        self->last_input_.store(kInputTouch);
        self->OnFingerDown(event->tfinger.fingerID, event->tfinger.x, event->tfinger.y);
        break;
      case SDL_EVENT_GAMEPAD_BUTTON_DOWN:
        self->last_input_.store(kInputGamepad);
        break;
      case SDL_EVENT_GAMEPAD_AXIS_MOTION:
        // A stick resting off-centre must not count; a real push or a trigger does.
        if (event->gaxis.value > 16000 || event->gaxis.value < -16000) {
          self->last_input_.store(kInputGamepad);
        }
        break;
      case SDL_EVENT_FINGER_MOTION:
        self->OnFingerMotion(event->tfinger.fingerID, event->tfinger.x, event->tfinger.y);
        break;
      case SDL_EVENT_FINGER_UP:
        self->OnFingerUp(event->tfinger.fingerID, event->tfinger.x, event->tfinger.y, false);
        break;
      case SDL_EVENT_FINGER_CANCELED:
        self->OnFingerUp(event->tfinger.fingerID, event->tfinger.x, event->tfinger.y, true);
        break;
      case SDL_EVENT_WILL_ENTER_BACKGROUND:
        self->OnBackground();
        break;
      default:
        break;
    }
    return true;
  }

  // ---- visibility and layout --------------------------------------------

  void UpdateVisibility() {
    const std::string mode = REXCVAR_GET(touch_controls);
    bool want = false;
    if (mode == "on") {
      want = true;
    } else if (mode == "auto") {
      // Whichever was used last: a controller button hides it, a touch shows it.
      // Before any input, it shows only if there is no controller.
      const int last_input = last_input_.load();
      want = last_input == kInputNone ? !SDL_HasGamepad() : last_input == kInputTouch;
    }
    if (want != visible_) {
      visible_ = want;
      if (!visible_) {
        ResetInteractionState();
      }
    }
    const bool system_ui = hooks_.is_system_ui_active && hooks_.is_system_ui_active();
    SetLookZoneEnabled(!system_ui);
  }

  void SetLookZoneEnabled(bool enabled) {
    if (look_zone_enabled_ == enabled) return;
    look_zone_enabled_ = enabled;
    if (enabled) return;
    // Drop a swipe in progress so it cannot keep turning the camera behind a dialog.
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    captures_.erase(std::remove_if(captures_.begin(), captures_.end(),
                                   [&](const Capture& capture) {
                                     return capture.control_index < controls.size() &&
                                            controls[capture.control_index].type ==
                                                TouchControlType::kLookSwipeZone;
                                   }),
                    captures_.end());
    ClearLookMotionState();
  }

  void SyncLayout() {
    auto& model = GetTouchRuntimeModel();
    const auto& controls = model.layout().controls;
    const TouchLayoutSpace space{0.0f, 0.0f, std::max(screen_width_, 0.0f),
                                 std::max(screen_height_, 0.0f)};
    if (model.layout_generation() != layout_generation_ || frames_.size() != controls.size()) {
      layout_generation_ = model.layout_generation();
      ResetInteractionState();
      const size_t count = controls.size();
      frames_.assign(count, TouchRect{});
      action_press_.assign(count, 0.0);
      action_suppressed_until_.assign(count, 0.0);
      secondary_press_.assign(count, 0.0);
      secondary_candidate_.assign(count, 0.0);
      look_vectors_.assign(count, TouchPoint{});
      look_times_.assign(count, 0.0);
      move_vectors_.assign(count, TouchPoint{});
      move_times_.assign(count, 0.0);
      move_control_index_ = SIZE_MAX;
      for (size_t i = 0; i < count; ++i) {
        if (controls[i].type == TouchControlType::kMoveStick &&
            controls[i].action != TouchAction::kLook && move_control_index_ == SIZE_MAX) {
          move_control_index_ = i;
        }
      }
    }
    for (size_t i = 0; i < controls.size(); ++i) {
      const TouchControlDefinition& control = controls[i];
      TouchRect frame = ResolveControlFrame(control, space);
      // A themed circle stays round, centred in its frame.
      if (model.layout().theme.enabled() && control.shape == TouchControlShape::kCircle &&
          control.type != TouchControlType::kLookSwipeZone) {
        const float side = std::min(frame.width, frame.height);
        frame.x += (frame.width - side) * 0.5f;
        frame.y += (frame.height - side) * 0.5f;
        frame.width = frame.height = side;
      }
      frames_[i] = frame;
    }
  }

  bool AcceptsTouches(size_t index) const {
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    if (index >= controls.size()) return false;
    return look_zone_enabled_ || controls[index].type != TouchControlType::kLookSwipeZone;
  }

  bool IsCaptured(size_t index) const {
    return std::any_of(captures_.begin(), captures_.end(),
                       [index](const Capture& c) { return c.control_index == index; });
  }

  // ---- double-tap bookkeeping -------------------------------------------

  static double DoubleTapWindow(const TouchControlDefinition& control) {
    return std::clamp(control.secondary_behavior.hold_seconds, 0.12f, 0.60f);
  }

  void TriggerSecondaryPulse(size_t index, double now) {
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    if (index >= secondary_press_.size() || index >= controls.size() ||
        controls[index].secondary_behavior.action == TouchAction::kNone) {
      return;
    }
    secondary_press_[index] = now;
  }

  bool HasPendingDoubleTap(size_t index, double now) const {
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    if (index >= secondary_candidate_.size() || index >= controls.size()) return false;
    const double candidate = secondary_candidate_[index];
    return candidate > 0.0 && (now - candidate) <= DoubleTapWindow(controls[index]);
  }

  bool ConsumeDoubleTap(size_t index, double now) {
    if (!HasPendingDoubleTap(index, now)) return false;
    secondary_candidate_[index] = 0.0;
    TriggerSecondaryPulse(index, now);
    return true;
  }

  void StoreDoubleTap(size_t index, double now) {
    if (index < secondary_candidate_.size()) secondary_candidate_[index] = now;
  }

  // ---- motion -----------------------------------------------------------

  void ClearLookMotionState() {
    std::fill(look_vectors_.begin(), look_vectors_.end(), TouchPoint{});
    std::fill(look_times_.begin(), look_times_.end(), 0.0);
    std::fill(move_vectors_.begin(), move_vectors_.end(), TouchPoint{});
    std::fill(move_times_.begin(), move_times_.end(), 0.0);
  }

  void ClearLookMotionStateFor(size_t index) {
    if (index >= look_vectors_.size() || index >= move_vectors_.size()) return;
    look_vectors_[index] = {};
    look_times_[index] = 0.0;
    move_vectors_[index] = {};
    move_times_[index] = 0.0;
  }

  void StoreAnalogMotion(TouchPoint vector, TouchAnalogOutput output, size_t index, double now,
                         const TouchAnalogTuning& tuning) {
    auto smooth = [&](TouchPoint previous, double previous_time) {
      const float smoothing = std::clamp(tuning.smoothing, 0.0f, 0.95f);
      if (smoothing <= 0.001f || previous_time <= 0.0 || now - previous_time >= LookHoldSeconds()) {
        return vector;
      }
      const float samples = std::clamp(static_cast<float>((now - previous_time) * 60.0), 0.25f, 4.0f);
      const float retain = std::pow(smoothing, samples);
      return TouchPoint{previous.x * retain + vector.x * (1.0f - retain),
                        previous.y * retain + vector.y * (1.0f - retain)};
    };
    if (output == TouchAnalogOutput::kLook && index < look_vectors_.size()) {
      look_vectors_[index] = smooth(look_vectors_[index], look_times_[index]);
      look_times_[index] = now;
    } else if (output == TouchAnalogOutput::kMove && index < move_vectors_.size()) {
      move_vectors_[index] = smooth(move_vectors_[index], move_times_[index]);
      move_times_[index] = now;
    }
  }

  void ResetInteractionState() {
    captures_.clear();
    std::fill(action_press_.begin(), action_press_.end(), 0.0);
    std::fill(action_suppressed_until_.begin(), action_suppressed_until_.end(), 0.0);
    std::fill(secondary_press_.begin(), secondary_press_.end(), 0.0);
    std::fill(secondary_candidate_.begin(), secondary_candidate_.end(), 0.0);
    ClearLookMotionState();
  }

  void OnBackground() {
    std::lock_guard<std::mutex> lock(mutex_);
    ResetInteractionState();
  }

  // ---- fingers ----------------------------------------------------------

  TouchPoint ToScreen(float x, float y) const {
    return TouchPoint{x * screen_width_, y * screen_height_};
  }

  void OnFingerDown(SDL_FingerID finger, float nx, float ny) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!visible_) return;
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    const size_t count = std::min(controls.size(), frames_.size());
    const TouchPoint point = ToScreen(nx, ny);
    int best = -1;
    uint8_t best_priority = 0;
    for (size_t i = 0; i < count; ++i) {
      if (!AcceptsTouches(i) || IsCaptured(i)) continue;
      if (!TouchControlContainsPoint(controls[i], frames_[i], point)) continue;
      if (best < 0 || controls[i].capture_priority > best_priority) {
        best = int(i);
        best_priority = controls[i].capture_priority;
      }
    }
    if (best < 0) return;

    Capture capture;
    capture.finger = finger;
    capture.control_index = size_t(best);
    capture.anchor_point = capture.current_point = point;
    capture.began_time = capture.last_motion_time = Now();
    const TouchControlDefinition& control = controls[capture.control_index];
    capture.combo_subzone = ResolveTouchComboSubzone(control, frames_[capture.control_index], point);

    if (control.type == TouchControlType::kActionButton &&
        capture.control_index < action_press_.size()) {
      const double tail_age = capture.began_time - action_press_[capture.control_index];
      if (tail_age >= 0.0 && tail_age < ButtonTapHoldSeconds()) {
        action_press_[capture.control_index] = 0.0;
        action_suppressed_until_[capture.control_index] =
            capture.began_time + kButtonRetapReleaseGapSeconds;
      }
    }
    if (control.hold_while_captured && control.action == TouchAction::kButtonB &&
        capture.control_index < action_press_.size()) {
      action_press_[capture.control_index] = capture.began_time;
    }
    captures_.push_back(capture);
  }

  void OnFingerMotion(SDL_FingerID finger, float nx, float ny) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!visible_) return;
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    auto it = std::find_if(captures_.begin(), captures_.end(),
                           [finger](const Capture& c) { return c.finger == finger; });
    if (it == captures_.end() || it->control_index >= controls.size()) return;

    const double now = Now();
    const TouchPoint new_point = ToScreen(nx, ny);
    const size_t index = it->control_index;
    const TouchControlDefinition& control = controls[index];
    Capture behavior = *it;
    behavior.current_point = new_point;
    if (control.type == TouchControlType::kMoveStick &&
        control.secondary_behavior.trigger == TouchInteractionTrigger::kDoubleTapForward &&
        index < frames_.size() && !it->secondary_behavior_triggered &&
        HasPendingDoubleTap(index, now) &&
        MoveStickCaptureQualifiesForDoubleTapForward(control, frames_[index],
                                                     ToInputCapture(behavior), now)) {
      it->secondary_behavior_triggered = ConsumeDoubleTap(index, now);
    }
    const TouchInteractionBehaviorState secondary =
        ResolveTouchInteractionBehaviorState(control.secondary_behavior, ToInputCapture(behavior),
                                             now);
    const TouchPoint delta{new_point.x - it->current_point.x, new_point.y - it->current_point.y};
    const double elapsed = std::max(now - it->last_motion_time, 1.0 / 240.0);
    const TouchAnalogOutput primary = EffectiveDragOutput(control);
    if (primary != TouchAnalogOutput::kNone) {
      StoreAnalogMotion(AnalogVectorForDelta(delta, elapsed, control.analog_tuning), primary, index,
                        now, control.analog_tuning);
    }
    if (secondary.active && secondary.analog_output != TouchAnalogOutput::kNone) {
      StoreAnalogMotion(AnalogVectorForDelta(delta, elapsed, secondary.analog_tuning),
                        secondary.analog_output, index, now, secondary.analog_tuning);
    }
    it->current_point = new_point;
    it->last_motion_time = now;
  }

  void OnFingerUp(SDL_FingerID finger, float nx, float ny, bool cancelled) {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto& controls = GetTouchRuntimeModel().layout().controls;
    auto it = std::find_if(captures_.begin(), captures_.end(),
                           [finger](const Capture& c) { return c.finger == finger; });
    if (it == captures_.end()) return;
    const double now = Now();
    const TouchPoint release = ToScreen(nx, ny);
    it->current_point = release;
    const size_t index = it->control_index;
    if (cancelled) {
      ClearLookMotionStateFor(index);
      if (index < controls.size() && controls[index].action == TouchAction::kButtonB &&
          index < action_press_.size()) {
        action_press_[index] = 0.0;
      }
    }
    if (!cancelled && index < controls.size() && index < frames_.size()) {
      const TouchControlDefinition& control = controls[index];
      const TouchRect& frame = frames_[index];
      if (control.type == TouchControlType::kActionButton) {
        const bool inside = TouchControlContainsPoint(control, frame, release);
        if (TouchControlUsesDeferredPrimaryTap(control) && index < action_press_.size()) {
          const TouchInteractionBehaviorState secondary = ResolveTouchInteractionBehaviorState(
              control.secondary_behavior, ToInputCapture(*it), now);
          if (inside && !secondary.active) action_press_[index] = now;
        } else if (inside && !control.hold_while_captured && index < action_press_.size()) {
          double press_time = now;
          if (index < action_suppressed_until_.size()) {
            press_time = std::max(press_time, action_suppressed_until_[index]);
          }
          action_press_[index] = press_time;
        }
        const bool quick_tap = (now - it->began_time) <= DoubleTapWindow(control);
        if (inside && quick_tap &&
            control.secondary_behavior.trigger == TouchInteractionTrigger::kDoubleTap &&
            TouchInteractionBehaviorConfigured(control.secondary_behavior)) {
          if (!ConsumeDoubleTap(index, now)) StoreDoubleTap(index, now);
        }
      } else if (control.type == TouchControlType::kMoveStick) {
        if (control.secondary_behavior.trigger == TouchInteractionTrigger::kDoubleTapForward &&
            TouchInteractionBehaviorConfigured(control.secondary_behavior) &&
            !it->secondary_behavior_triggered &&
            MoveStickCaptureQualifiesForDoubleTapForward(control, frame, ToInputCapture(*it),
                                                         now)) {
          if (!ConsumeDoubleTap(index, now)) StoreDoubleTap(index, now);
        }
      }
    }
    captures_.erase(it);
  }

  // ---- resolved state ---------------------------------------------------

  void PublishResolvedState() {
    auto& model = GetTouchRuntimeModel();
    TouchResolvedState state = {};
    state.gameplay_enabled = visible_;
    const auto& controls = model.layout().controls;
    const size_t control_count = std::min(controls.size(), frames_.size());
    const double now = Now();

    float held_look_scale = 1.0f;
    float held_move_scale = 1.0f;
    for (const Capture& capture : captures_) {
      if (capture.control_index >= control_count) continue;
      const TouchControlDefinition& control = controls[capture.control_index];
      if (control.type != TouchControlType::kActionButton) continue;
      const TouchInteractionBehaviorState secondary = ResolveTouchInteractionBehaviorState(
          control.secondary_behavior, ToInputCapture(capture), now);
      const bool active = control.hold_while_captured || secondary.active ||
                          TouchControlContainsPoint(control, frames_[capture.control_index],
                                                    capture.current_point);
      if (!active) continue;
      held_look_scale *= std::clamp(control.held_look_scale, 0.25f, 4.0f);
      held_move_scale *= std::clamp(control.held_move_scale, 0.25f, 4.0f);
    }
    held_look_scale = std::clamp(held_look_scale, 0.1f, 4.0f);
    held_move_scale = std::clamp(held_move_scale, 0.1f, 4.0f);

    for (const Capture& capture : captures_) {
      if (capture.control_index >= control_count) continue;
      const size_t index = capture.control_index;
      const TouchControlDefinition& control = controls[index];
      const TouchRect& frame = frames_[index];
      if (control.type == TouchControlType::kMoveStick) {
        bool dpad = true;
        switch (capture.combo_subzone) {
          case TouchComboSubzone::kDpadUp:
            state.buttons |= X_INPUT_GAMEPAD_DPAD_UP;
            break;
          case TouchComboSubzone::kDpadDown:
            state.buttons |= X_INPUT_GAMEPAD_DPAD_DOWN;
            break;
          case TouchComboSubzone::kDpadLeft:
            state.buttons |= X_INPUT_GAMEPAD_DPAD_LEFT;
            break;
          case TouchComboSubzone::kDpadRight:
            state.buttons |= X_INPUT_GAMEPAD_DPAD_RIGHT;
            break;
          default:
            dpad = false;
            break;
        }
        if (dpad) continue;
        const TouchPoint move =
            MoveStickUnitVectorForCapture(control, frame, ToInputCapture(capture));
        if (move.x != 0.0f || move.y != 0.0f) {
          if (control.action == TouchAction::kLook) {
            state.thumb_rx = TouchAxisFromUnit(move.x * held_look_scale);
            state.thumb_ry = TouchAxisFromUnit(-move.y * held_look_scale);
          } else {
            state.thumb_lx = TouchAxisFromUnit(move.x * held_move_scale);
            state.thumb_ly = TouchAxisFromUnit(-move.y * held_move_scale);
          }
        }
      } else if (control.type == TouchControlType::kActionButton) {
        const TouchInteractionBehaviorState secondary = ResolveTouchInteractionBehaviorState(
            control.secondary_behavior, ToInputCapture(capture), now);
        const bool active = control.hold_while_captured || secondary.active ||
                            TouchControlContainsPoint(control, frame, capture.current_point);
        const bool suppressed =
            index < action_suppressed_until_.size() && now < action_suppressed_until_[index];
        if (active) {
          const bool deferred = TouchControlUsesDeferredPrimaryTap(control);
          if (!suppressed && !deferred) ApplyTouchActionMapping(control, &state);
          if (secondary.active && control.secondary_behavior.action != TouchAction::kNone) {
            ApplyTouchActionMappingForAction(control.secondary_behavior.action, &state);
          }
          if (!control.hold_while_captured && !suppressed && !deferred &&
              index < action_press_.size()) {
            action_press_[index] = now;
          }
        }
      }
    }

    // Tapped buttons stay pressed for a minimum time after release.
    const float tap_hold = ButtonTapHoldSeconds();
    for (size_t i = 0; i < control_count; ++i) {
      const TouchControlDefinition& control = controls[i];
      if (control.type != TouchControlType::kActionButton ||
          (control.hold_while_captured && control.action != TouchAction::kButtonB) ||
          i >= action_press_.size()) {
        continue;
      }
      if ((now - action_press_[i]) < tap_hold) {
        if (i < action_suppressed_until_.size() && now < action_suppressed_until_[i]) continue;
        ApplyTouchActionMapping(control, &state);
      }
    }
    for (size_t i = 0; i < control_count; ++i) {
      const TouchControlDefinition& control = controls[i];
      if (control.secondary_behavior.action == TouchAction::kNone || i >= secondary_press_.size()) {
        continue;
      }
      if ((now - secondary_press_[i]) < tap_hold) {
        ApplyTouchActionMappingForAction(control.secondary_behavior.action, &state);
      }
    }

    // Swipes fade out over the hold time so a title that polls slowly still sees them.
    const float hold = LookHoldSeconds();
    TouchPoint right{};
    for (size_t i = 0; i < std::min(control_count, look_times_.size()); ++i) {
      if (look_times_[i] <= 0.0) continue;
      const double age = now - look_times_[i];
      if (age >= hold) continue;
      const float decay = std::clamp(1.0f - static_cast<float>(age / hold), 0.0f, 1.0f);
      BlendMaxMagnitude({look_vectors_[i].x * decay * held_look_scale,
                         look_vectors_[i].y * decay * held_look_scale},
                        &right);
    }
    TouchPoint left{};
    bool any_left = false;
    for (size_t i = 0; i < std::min(control_count, move_times_.size()); ++i) {
      if (move_times_[i] <= 0.0) continue;
      const double age = now - move_times_[i];
      if (age >= hold) continue;
      const float decay = std::clamp(1.0f - static_cast<float>(age / hold), 0.0f, 1.0f);
      const TouchPoint decayed{move_vectors_[i].x * decay * held_move_scale,
                               move_vectors_[i].y * decay * held_move_scale};
      BlendMaxMagnitude(decayed, &left);
      if (decayed.x != 0.0f || decayed.y != 0.0f) any_left = true;
    }
    const int16_t swipe_rx = TouchAxisFromUnit(right.x);
    const int16_t swipe_ry = TouchAxisFromUnit(right.y);
    if (std::abs(int(swipe_rx)) > std::abs(int(state.thumb_rx))) state.thumb_rx = swipe_rx;
    if (std::abs(int(swipe_ry)) > std::abs(int(state.thumb_ry))) state.thumb_ry = swipe_ry;
    if (any_left) {
      const int16_t swipe_lx = TouchAxisFromUnit(left.x);
      const int16_t swipe_ly = TouchAxisFromUnit(left.y);
      if (std::abs(int(swipe_lx)) > std::abs(int(state.thumb_lx))) state.thumb_lx = swipe_lx;
      if (std::abs(int(swipe_ly)) > std::abs(int(state.thumb_ly))) state.thumb_ly = swipe_ly;
    }

    // Titles detect input edges by packet number: bump it only on a change.
    if (!TouchStatesEqualIgnoringPacket(state, last_published_)) {
      state.packet_number = next_packet_++;
      if (next_packet_ == 0) next_packet_ = 1;
      last_published_ = state;
    } else {
      state.packet_number = last_published_.packet_number;
    }
    model.StoreResolvedState(state);
  }

  // ---- drawing ----------------------------------------------------------

  void DrawControls() {
    ImDrawList* draw = ImGui::GetForegroundDrawList();
    const auto& model = GetTouchRuntimeModel();
    const auto& layout = model.layout();
    const TouchLayoutTheme& theme = layout.theme;
    const float opacity = OpacityScale();
    const size_t count = std::min(layout.controls.size(), frames_.size());

    for (size_t i = 0; i < count; ++i) {
      const TouchControlDefinition& control = layout.controls[i];
      const TouchRect& f = frames_[i];
      if (control.type == TouchControlType::kLookSwipeZone &&
          control.normalized_frame.width >= 0.95f && control.normalized_frame.height >= 0.95f) {
        continue;  // the full-screen look zone never draws during gameplay
      }
      const bool active = IsCaptured(i);
      const float alpha = control.visual_opacity * opacity;
      const ImVec2 min(f.x, f.y), max(f.x + f.width, f.y + f.height);
      const ImVec2 centre(f.x + f.width * 0.5f, f.y + f.height * 0.5f);
      const float radius = std::min(f.width, f.height) * 0.5f;
      const float rim_width = theme.enabled() ? theme.rim_width * (screen_height_ / 540.0f) : 2.0f;

      ImU32 fill, edge;
      if (control.type == TouchControlType::kMoveStick) {
        fill = theme.enabled() ? Rgba(theme.stick_face, alpha) : IM_COL32(255, 255, 255, int(26 * alpha));
        edge = theme.enabled() ? Rgba(theme.rim, alpha * 0.8f) : IM_COL32(255, 255, 255, int(97 * alpha));
      } else if (control.type == TouchControlType::kLookSwipeZone) {
        fill = 0;
        edge = IM_COL32(255, 255, 255, int(31 * alpha));
      } else if (theme.enabled()) {
        fill = Rgba(active ? theme.face_edge : theme.face, alpha);
        edge = Rgba(active ? theme.rim_active : theme.rim, alpha);
      } else {
        fill = IM_COL32(255, 255, 255, int((active ? 56 : 20) * alpha));
        edge = IM_COL32(255, 255, 255, int(82 * alpha));
      }

      if (control.shape == TouchControlShape::kCircle &&
          control.type != TouchControlType::kLookSwipeZone) {
        if (fill) draw->AddCircleFilled(centre, radius, fill, 48);
        draw->AddCircle(centre, radius, edge, 48, rim_width);
      } else {
        const float rounding = std::min(f.width, f.height) * 0.28f;
        if (fill) draw->AddRectFilled(min, max, fill, rounding);
        draw->AddRect(min, max, edge, rounding, 0, rim_width);
      }

      if (control.type == TouchControlType::kMoveStick && control.move_with_dpad_ring) {
        const float r = radius * 0.86f;
        const float s = radius * 0.10f;
        const ImU32 arrow = theme.enabled() ? Rgba(theme.glyph, alpha * 0.55f)
                                            : IM_COL32(255, 255, 255, int(120 * alpha));
        draw->AddTriangleFilled({centre.x, centre.y - r - s}, {centre.x - s, centre.y - r + s},
                                {centre.x + s, centre.y - r + s}, arrow);
        draw->AddTriangleFilled({centre.x, centre.y + r + s}, {centre.x - s, centre.y + r - s},
                                {centre.x + s, centre.y + r - s}, arrow);
        draw->AddTriangleFilled({centre.x - r - s, centre.y}, {centre.x - r + s, centre.y - s},
                                {centre.x - r + s, centre.y + s}, arrow);
        draw->AddTriangleFilled({centre.x + r + s, centre.y}, {centre.x + r - s, centre.y - s},
                                {centre.x + r - s, centre.y + s}, arrow);
      }

      const std::string label = TouchControlVisibleLabel(control);
      if (!label.empty() && control.type != TouchControlType::kMoveStick) {
        const float font_size = std::min(f.width, f.height) * 0.30f;
        ImFont* font = ImGui::GetFont();
        const ImVec2 size = font->CalcTextSizeA(font_size, FLT_MAX, 0.0f, label.c_str());
        const ImU32 glyph = theme.enabled() ? Rgba(theme.glyph, alpha) : IM_COL32(255, 255, 255, int(230 * alpha));
        draw->AddText(font, font_size, {centre.x - size.x * 0.5f, centre.y - size.y * 0.5f}, glyph,
                      label.c_str());
      }
    }

    // The knob follows the thumb from where it landed, clamped to the stick's travel.
    if (move_control_index_ != SIZE_MAX && move_control_index_ < count) {
      for (const Capture& capture : captures_) {
        if (capture.control_index != move_control_index_ || IsDpadSubzone(capture.combo_subzone)) {
          continue;
        }
        const TouchRect& f = frames_[move_control_index_];
        const TouchControlDefinition& control = layout.controls[move_control_index_];
        const float outer = std::min(f.width, f.height) * std::max(control.activation_radius, 0.24f);
        TouchPoint delta{capture.current_point.x - capture.anchor_point.x,
                         capture.current_point.y - capture.anchor_point.y};
        const float distance = std::hypot(delta.x, delta.y);
        if (distance > outer && distance > 0.0f) {
          delta.x *= outer / distance;
          delta.y *= outer / distance;
        }
        const float knob = std::min(f.width, f.height) * 0.14f;
        const ImVec2 at(capture.anchor_point.x + delta.x, capture.anchor_point.y + delta.y);
        draw->AddCircleFilled(at, knob, theme.knob ? Rgba(theme.knob, opacity) : IM_COL32(20, 20, 22, int(230 * opacity)), 32);
        draw->AddCircle(at, knob, theme.rim ? Rgba(theme.rim, opacity) : IM_COL32(255, 255, 255, int(200 * opacity)), 32, 2.0f);
        break;
      }
    }
  }

  TouchControlsHooks hooks_;
  std::mutex mutex_;
  float screen_width_ = 0.0f;
  float screen_height_ = 0.0f;
  bool visible_ = false;
  static constexpr int kInputNone = 0, kInputTouch = 1, kInputGamepad = 2;
  std::atomic<int> last_input_{kInputNone};  // Set from the SDL event watch.
  bool look_zone_enabled_ = true;
  uint32_t layout_generation_ = UINT32_MAX;
  size_t move_control_index_ = SIZE_MAX;
  std::vector<TouchRect> frames_;
  std::vector<Capture> captures_;
  std::vector<double> action_press_, action_suppressed_until_, secondary_press_,
      secondary_candidate_, look_times_, move_times_;
  std::vector<TouchPoint> look_vectors_, move_vectors_;
  TouchResolvedState last_published_{};
  uint32_t next_packet_ = 1;
};

AndroidTouchOverlay* g_overlay = nullptr;

}  // namespace

void InstallTouchControls(rex::ui::Window* window, TouchControlsHooks hooks) {
  (void)window;
  if (g_overlay || !hooks.imgui_drawer) {
    return;
  }
  rex::ui::ImGuiDrawer* drawer = hooks.imgui_drawer;
  g_overlay = new AndroidTouchOverlay(drawer, std::move(hooks));
  REXLOG_INFO("Touch controls installed ({} controls, touch_controls = {})",
              GetTouchRuntimeModel().layout().controls.size(), REXCVAR_GET(touch_controls));
}

void RemoveTouchControls() {
  if (g_overlay) {
    g_overlay->Shutdown();
    g_overlay = nullptr;
  }
}

}  // namespace rex::input::touch

#endif  // REX_PLATFORM_ANDROID
