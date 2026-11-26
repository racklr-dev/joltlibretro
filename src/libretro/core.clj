(ns libretro.core
  "libretro frontend bindings over jolt.ffi.

  The shape follows jolt-lang/examples ffi-examples (app.portaudio): a
  `defcfn` signature is lowered to a Chez foreign-procedure at compile time,
  and a callback C invokes into jolt is a `ffi/foreign-callable` marked
  `:collect-safe`, because the core calls it while the jolt thread is parked
  inside a `:blocking` foreign call (retro_load_game / retro_run) - the GUI
  main-loop case the portaudio README names.

  A `const char*` field in a C struct is a POINTER in a layout: read the
  address, then ffi/ptr->string the NUL-terminated bytes.

  Callbacks live in libretro.run, the frontend; this namespace is the raw
  surface: signatures and layouts only."
  (:require [jolt.ffi :as ffi]))

;; --- core API ---------------------------------------------------------------
;; Signatures from libretro.h. Types are spelled literally: the FFI macros
;; lower a signature at compile time, so a layout or argtypes value cannot be
;; referred to by name here.

(ffi/defcfn retro-api-version "retro_api_version" [] :uint)
(ffi/defcfn retro-set-environment "retro_set_environment" [:pointer] :void)
(ffi/defcfn retro-set-video-refresh "retro_set_video_refresh" [:pointer] :void)
(ffi/defcfn retro-set-audio-sample "retro_set_audio_sample" [:pointer] :void)
(ffi/defcfn retro-set-audio-sample-batch "retro_set_audio_sample_batch" [:pointer] :void)
(ffi/defcfn retro-set-input-poll "retro_set_input_poll" [:pointer] :void)
(ffi/defcfn retro-set-input-state "retro_set_input_state" [:pointer] :void)
(ffi/defcfn retro-init "retro_init" [] :void)
(ffi/defcfn retro-deinit "retro_deinit" [] :void)
(ffi/defcfn retro-get-system-info "retro_get_system_info" [:pointer] :void)
(ffi/defcfn retro-get-system-av-info "retro_get_system_av_info" [:pointer] :void)
;; :blocking - the core calls back into jolt (env/video/audio/input) while
;; these calls are on the stack, so the thread is parked re-entrant.
(ffi/defcfn retro-load-game "retro_load_game" [:pointer] :bool :blocking)
(ffi/defcfn retro-run "retro_run" [] :void :blocking)
(ffi/defcfn retro-unload-game "retro_unload_game" [] :void)

;; --- struct layouts ---------------------------------------------------------
;; Compiled layouts are for reads/writes and sizeof only - never inside a
;; signature. bool is 1 byte; size_t is :ulong on x86-64 Linux; a char* field
;; is :pointer.

(def system-info-t
  (ffi/layout [:struct [[:library-name :pointer]
                        [:library-version :pointer]
                        [:valid-extensions :pointer]
                        [:need-fullpath :bool]
                        [:block-extract :bool]]]))

(def game-info-t
  (ffi/layout [:struct [[:path :pointer]
                        [:data :pointer]
                        [:size :ulong]
                        [:meta :pointer]]]))

;; --- convenience ------------------------------------------------------------

(defn read-str-field
  [info field]
  (let [p (ffi/read-field info system-info-t field)]
    (if (zero? p) nil (ffi/ptr->string p))))

(defn read-system-info
  "retro_get_system_info(&info) into a fresh layout, returned as a map."
  []
  (ffi/with-layout [info system-info-t]
    (retro-get-system-info info)
    {:library-name     (read-str-field info :library-name)
     :library-version  (read-str-field info :library-version)
     :valid-extensions (read-str-field info :valid-extensions)
     :need-fullpath    (ffi/read-field info system-info-t :need-fullpath)
     :block-extract    (ffi/read-field info system-info-t :block-extract)}))
