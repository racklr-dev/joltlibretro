;; Regression tests for the GL sink. Pure mode (default) runs headless:
;; viewport fitting (including the nil/non-numeric guard that caused the
;; real-display crash) and keyboard->joypad mapping. --gl mode additionally
;; needs a display (run under xvfb-run, or on a real display): it loads a ROM
;; and asserts the live sink-present! read a real allocation and fitted a
;; viewport inside it. It does NOT read the GL back buffer (that is
;; swap-timing-sensitive) and does not depend on xvfb honoring a resize (it
;; has no window manager), so it is deterministic in both environments.
(ns libretro.gl-test
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [libretro.core :as core]
            [libretro.gl :as gl]
            [libretro.run :as run]))

(def failures (atom 0))

(defn- check [label actual expected]
  (if (= actual expected)
    (run/log "PASS" label)
    (do (swap! failures inc)
        (run/log "FAIL" label "-> got" actual "want" expected))))

;; quicknes reports this 4:3 aspect for Super Tilt Bro (240x224 base).
(def ar 1.3333333730697632)

;; --- pure viewport fitting --------------------------------------------------
(defn pure-tests []
  (check "4:3 in 4:3-ish window" (gl/fit-viewport ar 598 448) [0 0 597 448])
  (check "wider window pillarboxes" (gl/fit-viewport ar 900 448) [151 0 597 448])
  (check "square window letterboxes" (gl/fit-viewport ar 448 448) [0 56 448 336])
  (check "tall window letterboxes" (gl/fit-viewport ar 400 800) [0 250 400 300])
  ;; the guard that crashed the operator: nil / non-numeric / non-positive must
  ;; return nil, never throw.
  (check "nil width -> nil" (gl/fit-viewport ar nil 448) nil)
  (check "nil height -> nil" (gl/fit-viewport ar 598 nil) nil)
  (check "nil aspect -> nil" (gl/fit-viewport nil 598 448) nil)
  (check "zero width -> nil" (gl/fit-viewport ar 0 448) nil)
  (check "negative height -> nil" (gl/fit-viewport ar 598 -1) nil)

  ;; --- HW render ABI layout (x86-64 libretro.h retro_hw_render_callback) ---
  ;; Offsets pinned against the C ABI: if jolt.ffi ever changes struct padding,
  ;; this catches it before a core reads the struct wrong.
  (check "hw-cb sizeof" (ffi/layout-size core/hw-render-callback-t) 64)
  (doseq [[f off] [[:context-type 0]
                   [:context-reset 8]
                   [:get-current-framebuffer 16]
                   [:get-proc-address 24]
                   [:depth 32]
                   [:stencil 33]
                   [:bottom-left-origin 34]
                   [:version-major 36]
                   [:version-minor 40]
                   [:cache-context 44]
                   [:context-destroy 48]
                   [:debug-context 56]]]
    (check (str "hw-cb " f " @ " off) (ffi/field-offset core/hw-render-callback-t f) off))

  ;; --- GL version string parse ---------------------------------------------
  (check "parse 4.5 core" (gl/parse-gl-version "4.5 (Core Profile) Mesa") [4 5])
  (check "parse 3.3.0" (gl/parse-gl-version "3.3.0") [3 3])
  (check "parse empty -> [3 3]" (gl/parse-gl-version nil) [3 3])

  ;; --- HW frame sentinel ----------------------------------------------------
  (check "hw sentinel is (void*)-1 unsigned" run/RETRO-HW-FRAME-BUFFER-VALID 18446744073709551615N)

  ;; --- HW get_proc_address resolution --------------------------------------
  (ffi/with-c-string [s "glClear"]
    (check "get_proc_address glClear" (ffi/pointer? (gl/hw-get-proc-address s)) true))
  (ffi/with-c-string [s "glNoSuchFnXYZ"]
    (check "get_proc_address miss -> 0" (zero? (gl/hw-get-proc-address s)) true))

  ;; --- keyboard -> joypad mapping ------------------------------------------
  (reset! run/keys-down #{})
  (ffi/with-layout [ev gl/gdk-event-key-t]
    (ffi/write-field ev gl/gdk-event-key-t :keyval 0x7a) ; z
    (gl/key-press-cb nil ev nil)
    (check "z press -> B held" (contains? @run/keys-down run/JOYPAD-B) true)
    (check "input-state reports B" (run/input-state 0 run/RETRO-DEVICE-JOYPAD 0 run/JOYPAD-B) 1)
    (check "input-state A still 0" (run/input-state 0 run/RETRO-DEVICE-JOYPAD 0 run/JOYPAD-A) 0)
    (gl/key-release-cb nil ev nil)
    (check "z release clears B" (contains? @run/keys-down run/JOYPAD-B) false)
    (check "input-state 0 after release" (run/input-state 0 run/RETRO-DEVICE-JOYPAD 0 run/JOYPAD-B) 0))

  ;; dpad + start/select map to their ids and a held key stays held across
  ;; repeated press events (set conj is idempotent).
  (reset! run/keys-down #{})
  (doseq [[kv joy] [[gl/GDK-KEY-UP run/JOYPAD-UP]
                    [gl/GDK-KEY-DOWN run/JOYPAD-DOWN]
                    [gl/GDK-KEY-LEFT run/JOYPAD-LEFT]
                    [gl/GDK-KEY-RIGHT run/JOYPAD-RIGHT]
                    [gl/GDK-KEY-RETURN run/JOYPAD-START]
                    [gl/GDK-KEY-BACKSPACE run/JOYPAD-SELECT]]]
    (ffi/with-layout [ev gl/gdk-event-key-t]
      (ffi/write-field ev gl/gdk-event-key-t :keyval kv)
      (gl/key-press-cb nil ev nil)
      (gl/key-press-cb nil ev nil)) ; repeat: must stay held
    (check (str "keyval " kv " held") (contains? @run/keys-down joy) true))

  ;; q sets the quit flag; Escape does too.
  (swap! gl/ctx assoc :quit false)
  (ffi/with-layout [ev gl/gdk-event-key-t]
    (ffi/write-field ev gl/gdk-event-key-t :keyval 0x71) ; q
    (gl/key-press-cb nil ev nil)
    (check "q sets quit" (:quit @gl/ctx) true)))

;; --- live window path (needs a display) ------------------------------------
(defn- assert-viewport-fits [label aspect]
  (let [area (:area @gl/ctx)
        gaw (gl/gtk-widget-get-allocated-width area)
        gah (gl/gtk-widget-get-allocated-height area)
        [aw ah] (:last-alloc @gl/ctx)
        [x y vw vh] (:last-viewport @gl/ctx)]
    (check (str label " sink saw live allocation") [aw ah] [gaw gah])
    (check (str label " viewport fits allocation") [x y vw vh]
           (gl/fit-viewport (double aspect) aw ah))
    (check (str label " viewport inside window")
           (and (<= 0 x) (<= 0 y) (<= (+ x vw) aw) (<= (+ y vh) ah)) true)))

(declare hw-env-checks)

(defn gl-tests [rom]
  (reset! run/keys-down #{})
  (let [sink (gl/->GLWindowSink nil (atom 16) (atom 0))]
    (when-not (run/setup! rom sink)
      (run/log "load failed")
      (System/exit 1))
    (try
      (hw-env-checks)
      (let [av (run/read-av-info)
            a (:aspect-ratio av)
            aspect (if (and a (pos? a)) (double a) ar)]
        (swap! gl/ctx assoc :aspect aspect)
        (dotimes [_ 10]
          (run/core-call :run)
          (run/sink-present! sink @run/framebuffer 0))
        (run/core-call :run)
        (run/sink-present! sink @run/framebuffer 0)
        (assert-viewport-fits "default" aspect)
        ;; Ask to grow wider (pillarbox). A real window manager honors this;
        ;; xvfb has none and may not. Assert only when the size took effect.
        (let [area (:area @gl/ctx)
              before [(gl/gtk-widget-get-allocated-width area)
                      (gl/gtk-widget-get-allocated-height area)]]
          (gl/gtk-window-resize (:window @gl/ctx) 900 448)
          (dotimes [_ 40] (gl/gtk-main-iteration-do false))
          (run/core-call :run)
          (run/sink-present! sink @run/framebuffer 0)
          (if (= before (:last-alloc @gl/ctx))
            (run/log "SKIP resize assertion (no window manager honored the resize)")
            (assert-viewport-fits "resized" aspect))))
      (finally (run/teardown! sink)))))

;; Prove the environment callback accepts SET_HW_RENDER and fills the
;; retro_hw_render_callback, without needing a real HW core. Runs against the
;; live GL sink gl-tests already started (setup! registered it in
;; run/hw-render-sink), so it does not open a second window.
(defn hw-env-checks []
  (ffi/with-layout [cb core/hw-render-callback-t]
    (ffi/write-field cb core/hw-render-callback-t :context-type run/RETRO-HW-CONTEXT-OPENGL-CORE)
    (check "SET_HW_RENDER accepted" (run/environment run/RETRO-ENVIRONMENT-SET-HW-RENDER cb) true)
    (check "hw-active set" @run/hw-active true)
    (check "context_reset callback set" (ffi/pointer? (ffi/read-field cb core/hw-render-callback-t :context-reset)) true)
    (check "get_current_framebuffer set" (ffi/pointer? (ffi/read-field cb core/hw-render-callback-t :get-current-framebuffer)) true)
    (check "get_proc_address set" (ffi/pointer? (ffi/read-field cb core/hw-render-callback-t :get-proc-address)) true)
    (check "depth true" (ffi/read-field cb core/hw-render-callback-t :depth) true)
    (check "stencil false (GtkGLArea default)" (ffi/read-field cb core/hw-render-callback-t :stencil) false)
    (check "bottom_left_origin true" (ffi/read-field cb core/hw-render-callback-t :bottom-left-origin) true)
    (check "version_major" (ffi/read-field cb core/hw-render-callback-t :version-major) (:gl-major @gl/ctx))
    (check "version_minor" (ffi/read-field cb core/hw-render-callback-t :version-minor) (:gl-minor @gl/ctx))
    (check "cache_context true" (ffi/read-field cb core/hw-render-callback-t :cache-context) true)
    (check "context_destroy null" (ffi/read-field cb core/hw-render-callback-t :context-destroy) 0)
    (check "debug_context false" (ffi/read-field cb core/hw-render-callback-t :debug-context) false))
  ;; An unsupported API (Vulkan = 6) must be declined and clear hw-active.
  (ffi/with-layout [cb core/hw-render-callback-t]
    (ffi/write-field cb core/hw-render-callback-t :context-type 6)
    (check "SET_HW_RENDER vulkan declined" (run/environment run/RETRO-ENVIRONMENT-SET-HW-RENDER cb) false)
    (check "hw-active reset false" @run/hw-active false)))

(defn -main [& args]
  (pure-tests)
  (when (some #{"--gl"} args)
    (gl-tests (or (first (remove #(str/starts-with? % "--") args))
                  "roms/super-tilt-bro.nes")))
  (run/log (if (zero? @failures) "ALL PASS" (str @failures " FAILURES")))
  (System/exit (if (zero? @failures) 0 1)))