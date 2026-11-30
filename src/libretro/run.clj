;; libretro frontend engine: load a core+ROM, run frames into a sink.
;;
;;   jolt play -- <rom> [frames]      ; headless: dump last frame as P6 PPM
;;   jolt play-tui -- <rom>          ; live terminal frontend (libretro.tui)
;;
;; Registers the six retro_set_* callbacks, drives retro_load_game and a
;; retro_run loop, decodes whatever pixel format the core announces via
;; RETRO_ENVIRONMENT_SET_PIXEL_FORMAT into an RGB framebuffer, and hands each
;; frame to a sink. Sinks are display-agnostic: PPM (here), the ANSI terminal
;; (libretro.tui), later GIF/SDL/VNC.
(ns libretro.run
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [jolt.fs :as fs]
            [libretro.core :as core]
            [libretro.cores :as cores]))

;; --- active core ------------------------------------------------------------
;; The engine drives whichever core map is current; setup! picks it from the
;; libretro.cores registry by ROM extension.
(def current-core (atom nil))

(defn core-call
  "Call entry point k on the active core."
  [k & args]
  (apply (k @current-core) args))

(defn log
  "Diagnostic to stderr, keeping stdout clean for a TUI/ANSI sink. Flushes so
  the line reaches the terminal (or a redirect file) before a native crash."
  [& xs]
  (binding [*out* *err*]
    (apply println xs)
    (flush)))

;; --- native stdout hygiene --------------------------------------------------
;; The core printf's diagnostics to fd 1 (stdout); keep stdout pure so the ANSI
;; frame stream is not polluted. libc symbols resolve from the process-global
;; namespace even though the core is the declared :jolt/native handle.
(ffi/defcfn c-dup "dup" [:int] :int)
(ffi/defcfn c-dup2 "dup2" [:int :int] :int)
(ffi/defcfn c-close "close" [:int] :int)
(ffi/defcfn c-fflush "fflush" [:pointer] :int)

(defn call-with-core-output-quiet
  "Run thunk with fd 1 (stdout) pointing at fd 2 (stderr), so the native core's
  printf diagnostics land on stderr, not in the frame on stdout."
  [thunk]
  (let [saved (c-dup 1)]
    (when (neg? saved)
      (throw (ex-info "dup(1) failed" {:errno (ffi/errno)})))
    (try
      (c-dup2 2 1)
      (thunk)
      (finally
        ;; Flush the C stdio buffer while fd 1 still points at stderr, so the
        ;; core's buffered printf diagnostics don't leak to stdout at exit.
        (c-fflush ffi/null)
        (c-dup2 saved 1)
        (c-close saved)))))

;; --- environment commands ---------------------------------------------------
(def ^:const RETRO-ENVIRONMENT-SET-PIXEL-FORMAT 10)
(def ^:const RETRO-ENVIRONMENT-GET-CAN-DUPE 3)
(def ^:const RETRO-ENVIRONMENT-SET-HW-RENDER 14)
(def ^:const RETRO-ENVIRONMENT-GET-PREFERRED-HW-RENDER 56)
(def ^:const RETRO-ENVIRONMENT-GET-SYSTEM-DIRECTORY 9)
(def ^:const RETRO-ENVIRONMENT-GET-VARIABLE 15)
(def ^:const RETRO-ENVIRONMENT-SET-VARIABLES 16)
(def ^:const RETRO-ENVIRONMENT-SET-SUPPORT-NO-GAME 18)
(def ^:const RETRO-ENVIRONMENT-GET-LOG-INTERFACE 27)
(def ^:const RETRO-ENVIRONMENT-GET-SAVE-DIRECTORY 31)
(def ^:const RETRO-ENVIRONMENT-SET-ROTATION 1)
(def ^:const RETRO-ENVIRONMENT-SHUTDOWN 7)
(def ^:const RETRO-ENVIRONMENT-SET-INPUT-DESCRIPTORS 11)
(def ^:const RETRO-ENVIRONMENT-GET-VARIABLE-UPDATE 17)
(def ^:const RETRO-ENVIRONMENT-SET-SYSTEM-AV-INFO 32)
(def ^:const RETRO-ENVIRONMENT-SET-CONTROLLER-INFO 35)
(def ^:const RETRO-ENVIRONMENT-SET-GEOMETRY 37)
(def ^:const RETRO-ENVIRONMENT-SET-MESSAGE 6)
(def ^:const RETRO-ENVIRONMENT-SET-PERFORMANCE-LEVEL 8)
(def ^:const RETRO-ENVIRONMENT-GET-CONTENT-DIRECTORY 30)
(def ^:const RETRO-ENVIRONMENT-SET-MESSAGE-EXT 60)
;; 42 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-SET-SUPPORT-ACHIEVEMENTS 65578)
(def ^:const RETRO-ENVIRONMENT-GET-INPUT-MAX-USERS 61)
;; 36 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-SET-MEMORY-MAPS 65572)
;; 81 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-GET-TARGET-SAMPLE-RATE 65617)
(def ^:const TARGET-SAMPLE-RATE 48000)
(def ^:const RETRO-ENVIRONMENT-GET-OVERSCAN 2)
(def ^:const RETRO-ENVIRONMENT-SET-KEYBOARD-CALLBACK 12)
(def ^:const RETRO-ENVIRONMENT-SET-DISK-CONTROL-INTERFACE 13)
(def ^:const RETRO-ENVIRONMENT-GET-LIBRETRO-PATH 19)
(def ^:const RETRO-ENVIRONMENT-SET-FRAME-TIME-CALLBACK 21)
(def ^:const RETRO-ENVIRONMENT-SET-AUDIO-CALLBACK 22)
(def ^:const RETRO-ENVIRONMENT-GET-RUMBLE-INTERFACE 23)
(def ^:const RETRO-ENVIRONMENT-GET-INPUT-DEVICE-CAPABILITIES 24)
(def ^:const RETRO-ENVIRONMENT-GET-PERF-INTERFACE 28)
(def ^:const RETRO-ENVIRONMENT-SET-PROC-ADDRESS-CALLBACK 33)
(def ^:const RETRO-ENVIRONMENT-SET-SUBSYSTEM-INFO 34)
(def ^:const RETRO-ENVIRONMENT-GET-USERNAME 38)
(def ^:const RETRO-ENVIRONMENT-GET-LANGUAGE 39)
(def ^:const RETRO-ENVIRONMENT-SET-SERIALIZATION-QUIRKS 44)
;; 45 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-GET-VFS-INTERFACE 65581)
(def ^:const RETRO-ENVIRONMENT-GET-CORE-OPTIONS-VERSION 52)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS 53)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS-INTL 54)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS-DISPLAY 55)
(def ^:const RETRO-ENVIRONMENT-GET-DISK-CONTROL-INTERFACE-VERSION 57)
(def ^:const RETRO-ENVIRONMENT-SET-DISK-CONTROL-EXT-INTERFACE 58)
(def ^:const RETRO-ENVIRONMENT-GET-MESSAGE-INTERFACE-VERSION 59)
(def ^:const RETRO-ENVIRONMENT-SET-AUDIO-BUFFER-STATUS-CALLBACK 62)
(def ^:const RETRO-ENVIRONMENT-SET-MINIMUM-AUDIO-LATENCY 63)
(def ^:const RETRO-ENVIRONMENT-SET-FASTFORWARDING-OVERRIDE 64)
(def ^:const RETRO-ENVIRONMENT-SET-CONTENT-INFO-OVERRIDE 65)
(def ^:const RETRO-ENVIRONMENT-GET-GAME-INFO-EXT 66)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS-V2 67)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS-V2-INTL 68)
(def ^:const RETRO-ENVIRONMENT-SET-CORE-OPTIONS-UPDATE-DISPLAY-CALLBACK 69)
(def ^:const RETRO-ENVIRONMENT-SET-VARIABLE 70)
;; 72 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-GET-SAVESTATE-CONTEXT 65608)
(def ^:const RETRO-ENVIRONMENT-GET-JIT-CAPABLE 74)
;; 86 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-GET-MEMORY-STATUS 65622)
(def ^:const RETRO-ENVIRONMENT-SET-SERIALIZATION-QUIRKS-2 87)

;; retro_get_memory_data/size ids.
(def ^:const RETRO-MEMORY-SAVE-RAM 0)
(def ^:const RETRO-MEMORY-RTC 1)
(def ^:const RETRO-MEMORY-SYSTEM-RAM 2)
(def ^:const RETRO-MEMORY-VIDEO-RAM 3)

;; retro_message_target values for SET_MESSAGE_EXT.
(def ^:const RETRO-MESSAGE-TARGET-ALL 0)
(def ^:const RETRO-MESSAGE-TARGET-OSD 1)
(def ^:const RETRO-MESSAGE-TARGET-LOG 2)

;; retro_hw_context_type values the GL sink accepts / offers (libretro.h).
(def ^:const RETRO-HW-CONTEXT-OPENGL 1)
(def ^:const RETRO-HW-CONTEXT-OPENGL-CORE 3)

;; (void*)-1: a HW core signals "swap the GL back buffer now" by passing this
;; as video_refresh's data. jolt pointers are unsigned 64-bit addresses, so the
;; sentinel arrives as 2^64-1, never -1 (verified via mmap MAP_FAILED).
(def RETRO-HW-FRAME-BUFFER-VALID 18446744073709551615N)

;; retro_variable {const char *key; const char *value;} for GET/SET_VARIABLE.
(def retro-variable-t
  (ffi/layout [:struct [[:key :pointer] [:value :pointer]]]))

;; retro_game_geometry {u32 base_width/height, max_width/height; float aspect_ratio}.
(def game-geometry-t
  (ffi/layout [:struct [[:base-width :uint]
                        [:base-height :uint]
                        [:max-width :uint]
                        [:max-height :uint]
                        [:aspect-ratio :float]]]))

;; retro_input_descriptor {u32 port, device, index, id; const char *description}.
(def input-descriptor-t
  (ffi/layout [:struct [[:port :uint]
                        [:device :uint]
                        [:index :uint]
                        [:id :uint]
                        [:description :pointer]]]))

;; retro_controller_description {const char *desc; unsigned id}.
(def controller-description-t
  (ffi/layout [:struct [[:desc :pointer]
                        [:id :uint]]]))

;; retro_controller_info {const retro_controller_description *types; u32 num_types}.
(def controller-info-t
  (ffi/layout [:struct [[:types :pointer]
                        [:num-types :uint]]]))

;; retro_message {const char *msg; unsigned frames}.
(def message-t
  (ffi/layout [:struct [[:msg :pointer]
                        [:frames :uint]]]))

;; retro_message_ext, the fields this frontend reads (msg/duration/priority/
;; level/target). The trailing progress byte is not read.
(def message-ext-t
  (ffi/layout [:struct [[:msg :pointer]
                        [:duration :uint]
                        [:priority :uint]
                        [:level :int]
                        [:target :int]]]))

;; retro_memory_descriptor (x86-64): flags u64, ptr, offset/start/select/
;; disconnect/len size_t, addrspace const char*.
(def memory-descriptor-t
  (ffi/layout [:struct [[:flags :uint64]
                        [:ptr :pointer]
                        [:offset :ulong]
                        [:start :ulong]
                        [:select :ulong]
                        [:disconnect :ulong]
                        [:len :ulong]
                        [:addrspace :pointer]]]))

;; retro_memory_map {const retro_memory_descriptor *descriptors; u32 num_descriptors}.
(def memory-map-t
  (ffi/layout [:struct [[:descriptors :pointer]
                        [:num-descriptors :uint]]]))

;; struct retro_log_callback { retro_log_printf_t log; }.
(def retro-log-callback-t
  (ffi/layout [:struct [[:log :pointer]]]))

;; struct retro_rumble_interface { retro_set_rumble_state_t set_rumble_state; }.
(def rumble-interface-t
  (ffi/layout [:struct [[:set-rumble-state :pointer]]]))

;; struct retro_game_info_ext (x86-64): 7 string ptrs, data ptr, size_t, two bools.
(def game-info-ext-t
  (ffi/layout [:struct [[:full-path :pointer]
                        [:archive-path :pointer]
                        [:archive-file :pointer]
                        [:dir :pointer]
                        [:name :pointer]
                        [:ext :pointer]
                        [:meta :pointer]
                        [:data :pointer]
                        [:size :ulong]
                        [:file-in-archive :bool]
                        [:persistent-data :bool]]]))

;; struct retro_system_content_info_override (x86-64).
(def content-info-override-t
  (ffi/layout [:struct [[:extensions :pointer]
                        [:need-fullpath :bool]
                        [:persistent-data :bool]]]))

;; struct retro_core_option_value { const char *value; const char *label; }.
(def core-option-value-t
  (ffi/layout [:struct [[:value :pointer]
                        [:label :pointer]]]))

;; struct retro_core_option_v2_definition (x86-64): 6 string ptrs, values[128],
;; default_value. RETRO_NUM_CORE_OPTION_VALUES_MAX is 128 in libretro.h.
(def core-option-v2-definition-t
  (ffi/layout [:struct [[:key :pointer]
                        [:desc :pointer]
                        [:info :pointer]
                        [:desc-categorized :pointer]
                        [:info-categorized :pointer]
                        [:category-key :pointer]
                        [:values [:array [:struct [[:value :pointer]
                                                   [:label :pointer]]] 128]]
                        [:default-value :pointer]]]))

;; struct retro_core_option_definition (legacy): 3 string ptrs, values[128], default.
(def core-option-definition-t
  (ffi/layout [:struct [[:key :pointer]
                        [:desc :pointer]
                        [:info :pointer]
                        [:values [:array [:struct [[:value :pointer]
                                                   [:label :pointer]]] 128]]
                        [:default-value :pointer]]]))

;; struct retro_core_option_v2_category { key; desc; info; }.
(def core-option-v2-category-t
  (ffi/layout [:struct [[:key :pointer]
                        [:desc :pointer]
                        [:info :pointer]]]))

;; struct retro_core_options_v2 { categories*; definitions*; }.
(def core-options-v2-t
  (ffi/layout [:struct [[:categories :pointer]
                        [:definitions :pointer]]]))

;; struct retro_core_options_v2_intl { us*; local*; }.
(def core-options-v2-intl-t
  (ffi/layout [:struct [[:us :pointer]
                        [:local :pointer]]]))

;; struct retro_core_option_display { key; visible bool; }.
(def core-option-display-t
  (ffi/layout [:struct [[:key :pointer]
                        [:visible :bool]]]))

;; struct retro_subsystem_memory_info { extension; type u32; }.
(def subsystem-memory-info-t
  (ffi/layout [:struct [[:extension :pointer]
                        [:type :uint]]]))

;; struct retro_subsystem_rom_info { desc; valid_extensions; 3 bools; memory*; num u32; }.
(def subsystem-rom-info-t
  (ffi/layout [:struct [[:desc :pointer]
                        [:valid-extensions :pointer]
                        [:need-fullpath :bool]
                        [:block-extract :bool]
                        [:required :bool]
                        [:memory :pointer]
                        [:num-memory :uint]]]))

;; struct retro_subsystem_info { desc; ident; roms*; num_roms u32; id u32; }.
(def subsystem-info-t
  (ffi/layout [:struct [[:desc :pointer]
                        [:ident :pointer]
                        [:roms :pointer]
                        [:num-roms :uint]
                        [:id :uint]]]))

;; Variadic log trampoline: retro_log_printf_t is (level, fmt, ...); jolt.ffi's
;; foreign-callable cannot read C varargs, so a tiny C shim (built by
;; install.sh into shim/jolt_log_shim.so) formats them with vsnprintf and
;; forwards the finished string to the fixed-signature shim-log callback. If
;; the shim is absent or fails to load, fall back to plain-core-log, which
;; prints only the raw format string (the formatted args are not read).
(defn log-shim-path [] (str cores/repo-home "/shim/jolt_log_shim.so"))

(defn try-load-shim []
  (try (ffi/load-library (log-shim-path))
       (catch Throwable _ (try (ffi/load-library "/tmp/jolt_log_shim.so")
                               (catch Throwable _ nil)))))

(defn shim-log
  [level msg]
  (log "[core" level "]" (ffi/ptr->string msg)))

(defonce shim-log-cb
  (ffi/foreign-callable shim-log [:uint :pointer] :void :collect-safe))

(defn plain-core-log
  "Fallback retro_log_printf_t with the varargs unread: level + raw fmt string."
  [level fmt]
  (log "[core" level "]" (ffi/ptr->string fmt)))

(defonce plain-core-log-cb
  (ffi/foreign-callable plain-core-log [:uint :pointer] :void :collect-safe))

(defonce log-shim-ready
  (delay
    (if-let [lib (try-load-shim)]
      (let [setf (ffi/pointer-fn [:pointer] :void)
            setp (ffi/find-symbol lib "jolt_log_set")
            cbp (ffi/find-symbol lib "jolt_log_cb")]
        (if (and setp cbp)
          (do (setf setp shim-log-cb) {:log-cb cbp})
          {:log-cb plain-core-log-cb}))
      {:log-cb plain-core-log-cb})))

;; libretro joypad device + button ids (libretro.h)
(def ^:const RETRO-DEVICE-JOYPAD 1)
(def ^:const JOYPAD-B 0)
(def ^:const JOYPAD-Y 1)
(def ^:const JOYPAD-SELECT 2)
(def ^:const JOYPAD-START 3)
(def ^:const JOYPAD-UP 4)
(def ^:const JOYPAD-DOWN 5)
(def ^:const JOYPAD-LEFT 6)
(def ^:const JOYPAD-RIGHT 7)
(def ^:const JOYPAD-A 8)
(def ^:const JOYPAD-X 9)
(def ^:const JOYPAD-L 10)
(def ^:const JOYPAD-R 11)

;; 0 = 0RGB1555 (default), 1 = XRGB8888, 2 = RGB565. Set by the core during
;; retro_load_game; read by video-refresh to size rows and by the decoder.
(def pixel-format (atom 0))

;; Environment commands already seen, so the per-frame stderr log prints each
;; unknown command once instead of every frame (quicknes re-asks 15/17 each run).
(def env-cmds-seen (atom #{}))
;; GET_VARIABLE keys already logged, so per-frame option reads don't spam stderr.
(def var-keys-seen (atom #{}))
;; GET_VARIABLE overrides: {key -> persistent C-string value}. Threaded
;; rendering off (Flycast's render thread would fight the main thread for the
;; GL context); single-threaded matches this sink's make-current-before-run
;; model. (A real BIOS in system/ is the documented boot path; the free reios
;; HLE BIOS is not forced here - it currently segfaults booting KOS homebrew.)
(def ^:private var-overrides
  (delay {"reicast_threaded_rendering" (ffi/string->ptr "disabled")}))
;; Flycast & other CD cores want BIOS/flash + save locations. Created lazily on
;; first ask; gitignored (BIOS is not redistributable).
(def system-dir (str cores/repo-home "/system/"))
(def save-dir (str cores/repo-home "/save/"))
;; The active sink, registered in sink-start!; the environment callback asks it
;; to fill the retro_hw_render_callback for SET_HW_RENDER. nil = software path.
(def hw-render-sink (atom nil))
;; True once a core accepted our SET_HW_RENDER answer (drives the HW frame loop).
(def hw-active (atom false))
;; Screen rotation announced via SET_ROTATION (0/90/180/270 CCW).
(def screen-rotation (atom 0))
;; True once the core asked to exit via SHUTDOWN; run-frames! stops on it.
(def shutdown-requested (atom false))
;; Latest geometry announced via SET_SYSTEM_AV_INFO / SET_GEOMETRY.
(def core-geometry (atom nil))
;; The ROM path being loaded; GET_CONTENT_DIRECTORY answers with its directory.
(def current-rom-path (atom nil))
;; The retro_game_info_ext answer, built during load-game so GET_GAME_INFO_EXT
;; hands the core path metadata (dir/name/ext) plus the data buffer. The struct
;; and its strings are caller-owned allocations leaked for the life of the
;; process (one per load, tiny), matching the GET_SYSTEM_DIRECTORY path-string
;; pattern; the data pointer is only valid while load-game runs (persistent_data
;; is false).
(def game-info-ext-answer (atom nil))

;; --- pixel decode -----------------------------------------------------------
(defn scale5 [v] (bit-or (bit-shift-left v 3) (bit-shift-right v 2)))
(defn scale6 [v] (bit-or (bit-shift-left v 2) (bit-shift-right v 4)))

(defn decode-pixel
  "One [r g b] triple from rowdata at column col, for the active format."
  [fmt bpp rowdata col]
  (let [o (* col bpp)]
    (case fmt
      1 ;; XRGB8888, little-endian: b g r x
      [(aget rowdata (+ o 2)) (aget rowdata (+ o 1)) (aget rowdata o)]
      2 ;; RGB565: rrrrr gggggg bbbbb
      (let [p (bit-or (aget rowdata o) (bit-shift-left (aget rowdata (inc o)) 8))]
        [(scale5 (bit-and (bit-shift-right p 11) 31))
         (scale6 (bit-and (bit-shift-right p 5) 63))
         (scale5 (bit-and p 31))])
      ;; 0 = 0RGB1555: 0 rrrrr ggggg bbbbb
      (let [p (bit-or (aget rowdata o) (bit-shift-left (aget rowdata (inc o)) 8))]
        [(scale5 (bit-and (bit-shift-right p 10) 31))
         (scale5 (bit-and (bit-shift-right p 5) 31))
         (scale5 (bit-and p 31))]))))

;; --- core option table walks -----------------------------------------------
(defn log-core-option-definitions
  "Walk a NULL-terminated array of core option definitions (key==NULL ends it)
  and log each option's key/default/desc once. layout is either
  core-option-v2-definition-t or core-option-definition-t (same field names)."
  [defs layout]
  (let [sz (ffi/layout-size layout)]
    (loop [i 0]
      (let [p (ffi/slice defs (* i sz))
            k (ffi/read-field p layout :key)]
        (when (and k (not (zero? k)))
          (let [d (ffi/read-field p layout :desc)
                dv (ffi/read-field p layout :default-value)]
            (log "[env]   option" (ffi/ptr->string k)
                 "=" (when (and dv (not (zero? dv))) (ffi/ptr->string dv))
                 "-" (when (and d (not (zero? d))) (ffi/ptr->string d)))
            (recur (inc i))))))))

(defn log-core-option-categories
  "Walk a NULL-terminated retro_core_option_v2_category array and log keys."
  [cats]
  (let [sz (ffi/layout-size core-option-v2-category-t)]
    (loop [i 0]
      (let [p (ffi/slice cats (* i sz))
            k (ffi/read-field p core-option-v2-category-t :key)]
        (when (and k (not (zero? k)))
          (log "[env]   category" (ffi/ptr->string k))
          (recur (inc i)))))))

;; --- environment callback ---------------------------------------------------
(declare sink-hw-render! sink-frame-begin! set-rumble-state-cb)

(defn environment
  "retro_environment_t: bool (*)(unsigned cmd, void *data)."
  [cmd data]
  (cond
    ;; The core announces the pixel format it will render in; accept it.
    (= cmd RETRO-ENVIRONMENT-SET-PIXEL-FORMAT)
    (do (reset! pixel-format (ffi/read data :uint))
        (log "[env] SET_PIXEL_FORMAT" @pixel-format)
        true)

    ;; gambatte REQUIRES frame duping: it returns false from retro_load_game
    ;; if this is not answered true. data is a bool* we must set.
    (= cmd RETRO-ENVIRONMENT-GET-CAN-DUPE)
    (do (ffi/write data :bool true)
        true)

    ;; HW cores ask for a GL context here. The active sink (GL) reads the
    ;; context_type the core wants and fills the retro_hw_render_callback
    ;; struct with its callbacks; a software sink declines so the core falls
    ;; back to its software path.
    (= cmd RETRO-ENVIRONMENT-SET-HW-RENDER)
    (let [sink @hw-render-sink
          ok (and sink (sink-hw-render! sink data))]
      (reset! hw-active (boolean ok))
      (log "[env] SET_HW_RENDER" (if ok "accepted" "declined"))
      (boolean ok))

    ;; Which GL context the frontend prefers (unsigned*). Flycast and friends
    ;; ask this before SET_HW_RENDER; answer OpenGL core profile, and decline
    ;; outright when no GL sink is active.
    (= cmd RETRO-ENVIRONMENT-GET-PREFERRED-HW-RENDER)
    (if @hw-render-sink
      (do (ffi/write data :uint RETRO-HW-CONTEXT-OPENGL-CORE)
          true)
      false)

    ;; Flycast & friends: BIOS/flash in <repo>/system, saves in <repo>/save.
    ;; libretro.h: the frontend malloc()s the path and the core free()s it, so
    ;; a fresh string->ptr per ask, never cached.
    (= cmd RETRO-ENVIRONMENT-GET-SYSTEM-DIRECTORY)
    (do (fs/create-dirs system-dir)
        (ffi/write data :pointer (ffi/string->ptr system-dir))
        (log "[env] GET_SYSTEM_DIRECTORY" system-dir)
        true)

    (= cmd RETRO-ENVIRONMENT-GET-SAVE-DIRECTORY)
    (do (fs/create-dirs save-dir)
        (ffi/write data :pointer (ffi/string->ptr save-dir))
        (log "[env] GET_SAVE_DIRECTORY" save-dir)
        true)

    ;; Core publishes its option table (NULL-terminated retro_variable*): each
    ;; {key, value} with value = the core's default. Walk it once and log, so
    ;; the option names + defaults are visible; accept the table.
    (= cmd RETRO-ENVIRONMENT-SET-VARIABLES)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [sz (ffi/layout-size retro-variable-t)]
            (loop [i 0]
              (let [p (ffi/slice data (* i sz))
                    k (ffi/read-field p retro-variable-t :key)]
                (when (and k (not (zero? k)))
                  (let [v (ffi/read-field p retro-variable-t :value)
                        vs (when (and v (not (zero? v))) (ffi/ptr->string v))]
                    (log "[env]   var" (ffi/ptr->string k) "=" (or vs "")))
                  (recur (inc i)))))))
        true)

    ;; Core option read: override the few we care about (single-threaded render);
    ;; everything else -> false (NULL value -> core default), logging each key once.
    (= cmd RETRO-ENVIRONMENT-GET-VARIABLE)
    (let [k (ffi/read-field data retro-variable-t :key)
          key (when (and k (not (zero? k))) (ffi/ptr->string k))
          vptr (get @var-overrides key)]
      (if vptr
        (do (ffi/write-field data retro-variable-t :value vptr)
            (log "[env] GET_VARIABLE" key "-> overridden")
            true)
        (do (when (and key (not (contains? @var-keys-seen key)))
              (swap! var-keys-seen conj key)
              (log "[env] GET_VARIABLE" key "(default)"))
            false)))

    ;; Core says whether it can run without a game; we host either way.
    (= cmd RETRO-ENVIRONMENT-SET-SUPPORT-NO-GAME)
    (do (log "[env] SET_SUPPORT_NO_GAME" (ffi/read data :bool))
        true)

    ;; Log interface: hand the core the vsnprintf trampoline, so the core's
    ;; diagnostics arrive fully formatted on stderr.
    (= cmd RETRO-ENVIRONMENT-GET-LOG-INTERFACE)
    (do (ffi/write-field data retro-log-callback-t :log (:log-cb @log-shim-ready))
        (log "[env] GET_LOG_INTERFACE provided (formatted)")
        true)

    ;; Core requests a screen rotation (0/90/180/270 CCW); store for sinks.
    (= cmd RETRO-ENVIRONMENT-SET-ROTATION)
    (do (reset! screen-rotation (ffi/read data :uint))
        (log "[env] SET_ROTATION" @screen-rotation)
        true)

    ;; Core announces output geometry during load (av_info is geometry+timing;
    ;; the geometry prefix is what we keep).
    (= cmd RETRO-ENVIRONMENT-SET-SYSTEM-AV-INFO)
    (do (reset! core-geometry
                {:base-width  (ffi/read-field data game-geometry-t :base-width)
                 :base-height (ffi/read-field data game-geometry-t :base-height)
                 :max-width   (ffi/read-field data game-geometry-t :max-width)
                 :max-height  (ffi/read-field data game-geometry-t :max-height)})
        (log "[env] SET_SYSTEM_AV_INFO" (:base-width @core-geometry) "x" (:base-height @core-geometry))
        true)

    (= cmd RETRO-ENVIRONMENT-SET-GEOMETRY)
    (do (reset! core-geometry
                {:base-width  (ffi/read-field data game-geometry-t :base-width)
                 :base-height (ffi/read-field data game-geometry-t :base-height)
                 :max-width   (ffi/read-field data game-geometry-t :max-width)
                 :max-height  (ffi/read-field data game-geometry-t :max-height)})
        (log "[env] SET_GEOMETRY" (:base-width @core-geometry) "x" (:base-height @core-geometry))
        true)

    ;; Core publishes its controller port device types; log each once.
    (= cmd RETRO-ENVIRONMENT-SET-CONTROLLER-INFO)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [types (ffi/read-field data controller-info-t :types)
                n     (ffi/read-field data controller-info-t :num-types)
                sz    (ffi/layout-size controller-description-t)]
            (log "[env] SET_CONTROLLER_INFO" n "type(s)")
            (dotimes [i n]
              (let [p (ffi/slice types (* i sz))
                    d (ffi/read-field p controller-description-t :desc)]
                (log "[env]   type" i "id" (ffi/read-field p controller-description-t :id)
                     "=" (when (and d (not (zero? d))) (ffi/ptr->string d)))))))
        true)

    ;; Core publishes its memory map (RAM watch / cheats); walk + log once.
    (= cmd RETRO-ENVIRONMENT-SET-MEMORY-MAPS)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [descs (ffi/read-field data memory-map-t :descriptors)
                n     (ffi/read-field data memory-map-t :num-descriptors)
                sz    (ffi/layout-size memory-descriptor-t)]
            (log "[env] SET_MEMORY_MAPS" n "descriptor(s)")
            (dotimes [i n]
              (let [p (ffi/slice descs (* i sz))
                    nm (ffi/read-field p memory-descriptor-t :addrspace)]
                (log "[env]   mem" i
                     "start" (ffi/read-field p memory-descriptor-t :start)
                     "len" (ffi/read-field p memory-descriptor-t :len)
                     "select" (ffi/read-field p memory-descriptor-t :select)
                     "=" (when (and nm (not (zero? nm))) (ffi/ptr->string nm)))))))
        true)

    ;; Core publishes button/input descriptors (NULL-terminated array).
    (= cmd RETRO-ENVIRONMENT-SET-INPUT-DESCRIPTORS)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [sz (ffi/layout-size input-descriptor-t)]
            (loop [i 0]
              (let [p (ffi/slice data (* i sz))
                    d (ffi/read-field p input-descriptor-t :description)]
                (when (and d (not (zero? d)))
                  (log "[env]   input p" (ffi/read-field p input-descriptor-t :port)
                       "dev" (ffi/read-field p input-descriptor-t :device)
                       "id" (ffi/read-field p input-descriptor-t :id)
                       "=" (ffi/ptr->string d))
                  (recur (inc i)))))))
        true)

    ;; No option changes to report (the frontend never mutates options yet).
    (= cmd RETRO-ENVIRONMENT-GET-VARIABLE-UPDATE)
    (do (ffi/write data :bool false)
        true)

    ;; Core-initiated exit (game menu / emulated power-off).
    (= cmd RETRO-ENVIRONMENT-SHUTDOWN)
    (do (reset! shutdown-requested true)
        (log "[env] SHUTDOWN")
        true)

    ;; Core shows an on-screen message (legacy API).
    (= cmd RETRO-ENVIRONMENT-SET-MESSAGE)
    (do (let [m (ffi/read-field data message-t :msg)]
          (log "[env] MESSAGE" (when (and m (not (zero? m))) (ffi/ptr->string m))))
        true)

    ;; Core shows an on-screen/log message (extended API).
    (= cmd RETRO-ENVIRONMENT-SET-MESSAGE-EXT)
    (do (let [m (ffi/read-field data message-ext-t :msg)
              target (ffi/read-field data message-ext-t :target)]
          (log "[env] MESSAGE_EXT target" target
               (when (and m (not (zero? m))) (ffi/ptr->string m))))
        true)

    ;; Core declares it supports achievements.
    (= cmd RETRO-ENVIRONMENT-SET-SUPPORT-ACHIEVEMENTS)
    (do (log "[env] SET_SUPPORT_ACHIEVEMENTS" (ffi/read data :bool))
        true)

    ;; Core gives a performance hint; informational.
    (= cmd RETRO-ENVIRONMENT-SET-PERFORMANCE-LEVEL)
    (do (log "[env] SET_PERFORMANCE_LEVEL" (ffi/read data :uint))
        true)

    ;; Where the current content lives (dir of the loaded ROM).
    (= cmd RETRO-ENVIRONMENT-GET-CONTENT-DIRECTORY)
    (let [rom @current-rom-path
          dir (if rom
                (let [i (str/last-index-of rom "/")]
                  (if (and i (pos? i)) (subs rom 0 i) "."))
                ".")]
      (ffi/write data :pointer (ffi/string->ptr dir))
      (log "[env] GET_CONTENT_DIRECTORY" dir)
      true)

    ;; How many local players we host (port 0 only).
    (= cmd RETRO-ENVIRONMENT-GET-INPUT-MAX-USERS)
    (do (ffi/write data :uint 1)
        true)

    ;; Target audio sample rate for the core's mixer.
    (= cmd RETRO-ENVIRONMENT-GET-TARGET-SAMPLE-RATE)
    (do (ffi/write data :uint TARGET-SAMPLE-RATE)
        true)

    ;; Does the frontend crop overscan borders? No (sinks show the full frame).
    (= cmd RETRO-ENVIRONMENT-GET-OVERSCAN)
    (do (ffi/write data :bool false)
        true)

    ;; Core provides a keyboard callback; accepted, but this host drives the
    ;; joypad only, so the callback is never invoked.
    (= cmd RETRO-ENVIRONMENT-SET-KEYBOARD-CALLBACK)
    (do (log "[env] SET_KEYBOARD_CALLBACK")
        true)

    ;; Core provides disk-swap callbacks (legacy). Accepted: single-disc loads
    ;; never need them, and a multi-disc CD core can still be driven by its own
    ;; internal track list for the smoke tests.
    (= cmd RETRO-ENVIRONMENT-SET-DISK-CONTROL-INTERFACE)
    (do (log "[env] SET_DISK_CONTROL_INTERFACE accepted")
        true)

    ;; Path to the frontend library/binary.
    (= cmd RETRO-ENVIRONMENT-GET-LIBRETRO-PATH)
    (do (ffi/write data :pointer (ffi/string->ptr (str cores/repo-home "/")))
        (log "[env] GET_LIBRETRO_PATH" cores/repo-home)
        true)

    ;; Core provides a frame-time callback. Accepted; the headless pump runs as
    ;; fast as it can and doesn't consult it (a live sink can later).
    (= cmd RETRO-ENVIRONMENT-SET-FRAME-TIME-CALLBACK)
    (do (log "[env] SET_FRAME_TIME_CALLBACK accepted")
        true)

    ;; Core provides an async-audio callback. This headless frontend has no
    ;; audio device, so decline: the core must fall back to audio_sample/batch
    ;; (which are wired as no-op counters), per the libretro.h contract.
    (= cmd RETRO-ENVIRONMENT-SET-AUDIO-CALLBACK)
    (do (log "[env] SET_AUDIO_CALLBACK declined (no audio device)")
        false)

    ;; Frontend fills retro_rumble_interface; this host has no motors, so the
    ;; set_rumble_state always reports false.
    (= cmd RETRO-ENVIRONMENT-GET-RUMBLE-INTERFACE)
    (do (ffi/write-field data rumble-interface-t :set-rumble-state set-rumble-state-cb)
        (log "[env] GET_RUMBLE_INTERFACE provided (no-op)")
        true)

    ;; Bitmask of RETRO_DEVICE_* the frontend supports: JOYPAD only.
    (= cmd RETRO-ENVIRONMENT-GET-INPUT-DEVICE-CAPABILITIES)
    (do (ffi/write data :uint64 (bit-shift-left 1 RETRO-DEVICE-JOYPAD))
        true)

    ;; Performance counters: not instrumented, decline.
    (= cmd RETRO-ENVIRONMENT-GET-PERF-INTERFACE)
    (do (log "[env] GET_PERF_INTERFACE declined")
        false)

    ;; Core provides retro_get_proc_address (GL function lookup); accepted.
    (= cmd RETRO-ENVIRONMENT-SET-PROC-ADDRESS-CALLBACK)
    (do (log "[env] SET_PROC_ADDRESS_CALLBACK")
        true)

    ;; Core publishes its subsystem table (arcade/multi-file sets); walk + log once.
    (= cmd RETRO-ENVIRONMENT-SET-SUBSYSTEM-INFO)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [sz (ffi/layout-size subsystem-info-t)]
            (loop [i 0]
              (let [p (ffi/slice data (* i sz))
                    desc (ffi/read-field p subsystem-info-t :desc)]
                (when (and desc (not (zero? desc)))
                  (let [ident (ffi/read-field p subsystem-info-t :ident)]
                    (log "[env]   subsystem" i
                         (ffi/ptr->string desc)
                         "ident" (when (and ident (not (zero? ident))) (ffi/ptr->string ident))
                         "roms" (ffi/read-field p subsystem-info-t :num-roms)
                         "id" (ffi/read-field p subsystem-info-t :id))
                    (recur (inc i))))))))
        true)

    ;; System username, for netplay/save metadata. data may be NULL = the core
    ;; should use a default name (libretro.h); answer true without writing.
    (= cmd RETRO-ENVIRONMENT-GET-USERNAME)
    (if (ffi/null? data)
      (do (log "[env] GET_USERNAME (probe)")
          true)
      (do (ffi/write data :pointer (ffi/string->ptr (or (System/getenv "USER") "player")))
          true))

    ;; retro_language id; 0 = English.
    (= cmd RETRO-ENVIRONMENT-GET-LANGUAGE)
    (do (ffi/write data :uint 0)
        true)

    ;; Core announces serialization quirks (u64 bitmask); informational.
    (= cmd RETRO-ENVIRONMENT-SET-SERIALIZATION-QUIRKS)
    (do (log "[env] SET_SERIALIZATION_QUIRKS" (ffi/read data :uint64))
        true)

    ;; Second-generation serialization quirks.
    (= cmd RETRO-ENVIRONMENT-SET-SERIALIZATION-QUIRKS-2)
    (do (log "[env] SET_SERIALIZATION_QUIRKS_2" (ffi/read data :uint64))
        true)

    ;; VFS interface: decline so cores fall back to libc file I/O, which is
    ;; exactly what a headless host wants (no sandboxing, no redirection).
    (= cmd RETRO-ENVIRONMENT-GET-VFS-INTERFACE)
    (do (log "[env] GET_VFS_INTERFACE declined (libc passthrough)")
        false)

    ;; Core options API version the frontend speaks: 2 (categorized V2).
    (= cmd RETRO-ENVIRONMENT-GET-CORE-OPTIONS-VERSION)
    (do (ffi/write data :uint 2)
        true)

    ;; Legacy core option table (NULL-terminated retro_core_option_definition*).
    ;; data may be NULL = "remove all existing options" (libretro.h).
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS)
    (if (ffi/null? data)
      (do (log "[env] SET_CORE_OPTIONS (NULL: no options)")
          true)
      (do (when-not (contains? @env-cmds-seen cmd)
            (swap! env-cmds-seen conj cmd)
            (log "[env] SET_CORE_OPTIONS")
            (log-core-option-definitions data core-option-definition-t))
          true))

    ;; Legacy internationalized options: {us, local}; log the us table.
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS-INTL)
    (do (when-not (contains? @env-cmds-seen cmd)
          (swap! env-cmds-seen conj cmd)
          (let [us (ffi/read-field data core-options-v2-intl-t :us)]
            (log "[env] SET_CORE_OPTIONS_INTL")
            (when (and us (not (zero? us)))
              (log-core-option-definitions us core-option-definition-t))))
        true)

    ;; Core sets per-option visibility (hint only); accept + log once. data may
    ;; be NULL = "is this available?" probe (libretro.h).
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS-DISPLAY)
    (if (ffi/null? data)
      (do (log "[env] SET_CORE_OPTIONS_DISPLAY (probe)")
          true)
      (do (let [k (ffi/read-field data core-option-display-t :key)]
            (log "[env] SET_CORE_OPTIONS_DISPLAY"
                 (when (and k (not (zero? k))) (ffi/ptr->string k))
                 "visible" (ffi/read-field data core-option-display-t :visible)))
          true))

    ;; Disk control interface version: 1 = use the EXT interface.
    (= cmd RETRO-ENVIRONMENT-GET-DISK-CONTROL-INTERFACE-VERSION)
    (do (ffi/write data :uint 1)
        true)

    ;; Extended disk control (multi-disc CD with image paths/labels); accepted.
    (= cmd RETRO-ENVIRONMENT-SET-DISK-CONTROL-EXT-INTERFACE)
    (do (log "[env] SET_DISK_CONTROL_EXT_INTERFACE accepted")
        true)

    ;; Message interface version: 1 = SET_MESSAGE_EXT supported.
    (= cmd RETRO-ENVIRONMENT-GET-MESSAGE-INTERFACE-VERSION)
    (do (ffi/write data :uint 1)
        true)

    ;; Core provides an audio buffer status callback; accepted (not driven).
    (= cmd RETRO-ENVIRONMENT-SET-AUDIO-BUFFER-STATUS-CALLBACK)
    (do (log "[env] SET_AUDIO_BUFFER_STATUS_CALLBACK accepted")
        true)

    ;; Core requests a minimum audio latency; accept the hint.
    (= cmd RETRO-ENVIRONMENT-SET-MINIMUM-AUDIO-LATENCY)
    (do (log "[env] SET_MINIMUM_AUDIO_LATENCY" (ffi/read data :double))
        true)

    ;; Core overrides fast-forwarding; accept + log.
    (= cmd RETRO-ENVIRONMENT-SET-FASTFORWARDING-OVERRIDE)
    (do (log "[env] SET_FASTFORWARDING_OVERRIDE")
        true)

    ;; Core publishes content-info overrides (per-extension load semantics).
    ;; Walk + log once, then accept.
    (= cmd RETRO-ENVIRONMENT-SET-CONTENT-INFO-OVERRIDE)
    (if (ffi/null? data)
      ;; NULL data = "is this call available?" probe (libretro.h).
      (do (log "[env] SET_CONTENT_INFO_OVERRIDE (availability probe)")
          true)
      (do (when-not (contains? @env-cmds-seen cmd)
            (swap! env-cmds-seen conj cmd)
            (let [sz (ffi/layout-size content-info-override-t)]
              (log "[env] SET_CONTENT_INFO_OVERRIDE")
              (loop [i 0]
                (let [p (ffi/slice data (* i sz))
                      exts (ffi/read-field p content-info-override-t :extensions)]
                  (when (and exts (not (zero? exts)))
                    (log "[env]   override" (ffi/ptr->string exts)
                         "fullpath" (ffi/read-field p content-info-override-t :need-fullpath)
                         "persistent" (ffi/read-field p content-info-override-t :persistent-data))
                    (recur (inc i)))))))
          true))

    ;; Core asks for extended info about the loaded game (dir/name/ext/data).
    ;; Hand it the retro_game_info_ext built during load-game.
    (= cmd RETRO-ENVIRONMENT-GET-GAME-INFO-EXT)
    (if-let [ext @game-info-ext-answer]
      (do (ffi/write data :pointer ext)
          true)
      (do (log "[env] GET_GAME_INFO_EXT (no game loaded)")
          false))

    ;; V2 core options: {categories, definitions}; log both once, accept.
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS-V2)
    (if (ffi/null? data)
      (do (log "[env] SET_CORE_OPTIONS_V2 (NULL: no options)")
          true)
      (do (when-not (contains? @env-cmds-seen cmd)
            (swap! env-cmds-seen conj cmd)
            (log "[env] SET_CORE_OPTIONS_V2")
            (let [cats (ffi/read-field data core-options-v2-t :categories)
                  defs (ffi/read-field data core-options-v2-t :definitions)]
              (when (and cats (not (zero? cats)))
                (log-core-option-categories cats))
              (when (and defs (not (zero? defs)))
                (log-core-option-definitions defs core-option-v2-definition-t))))
          true))

    ;; V2 internationalized options: {us, local}; log the us table.
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS-V2-INTL)
    (if (ffi/null? data)
      (do (log "[env] SET_CORE_OPTIONS_V2_INTL (NULL: no options)")
          true)
      (do (when-not (contains? @env-cmds-seen cmd)
            (swap! env-cmds-seen conj cmd)
            (log "[env] SET_CORE_OPTIONS_V2_INTL")
            (let [us (ffi/read-field data core-options-v2-intl-t :us)]
              (when (and us (not (zero? us)))
                (let [cats (ffi/read-field us core-options-v2-t :categories)
                      defs (ffi/read-field us core-options-v2-t :definitions)]
                  (when (and cats (not (zero? cats)))
                    (log-core-option-categories cats))
                  (when (and defs (not (zero? defs)))
                    (log-core-option-definitions defs core-option-v2-definition-t))))))
          true))

    ;; Core registers a callback to re-evaluate option visibility; accept.
    (= cmd RETRO-ENVIRONMENT-SET-CORE-OPTIONS-UPDATE-DISPLAY-CALLBACK)
    (do (log "[env] SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK accepted")
        true)

    ;; Core is changing an option's value (in-core hotkey/migration); accept
    ;; and log key=value. data may be NULL = "is this call available?" probe
    ;; (libretro.h), in which case answer true without reading.
    (= cmd RETRO-ENVIRONMENT-SET-VARIABLE)
    (if (ffi/null? data)
      (do (log "[env] SET_VARIABLE (availability probe)")
          true)
      (let [k (ffi/read-field data retro-variable-t :key)
            v (ffi/read-field data retro-variable-t :value)]
        (log "[env] SET_VARIABLE"
             (when (and k (not (zero? k))) (ffi/ptr->string k))
             "=" (when (and v (not (zero? v))) (ffi/ptr->string v)))
        true))

    ;; Savestate context (how the frontend uses state): NORMAL. data may be
    ;; NULL = "is this available?" probe (libretro.h); answer true without
    ;; writing in that case.
    (= cmd RETRO-ENVIRONMENT-GET-SAVESTATE-CONTEXT)
    (if (ffi/null? data)
      (do (log "[env] GET_SAVESTATE_CONTEXT (probe)")
          true)
      (do (ffi/write data :uint 0)
          true))

    ;; JIT capability: this frontend doesn't provide a JIT.
    (= cmd RETRO-ENVIRONMENT-GET-JIT-CAPABLE)
    (do (ffi/write data :bool false)
        true)

    ;; Memory status (out struct): report no tracked blocks yet.
    (= cmd RETRO-ENVIRONMENT-GET-MEMORY-STATUS)
    (do (log "[env] GET_MEMORY_STATUS")
        false)

    :else
    (do (when (and (< cmd 100)
                   (not (contains? @env-cmds-seen cmd)))
          (swap! env-cmds-seen conj cmd)
          (log "[env] cmd" cmd))  ; log each unknown command once
        false)))

(def environment-cb
  (ffi/foreign-callable environment [:uint :pointer] :bool :collect-safe))

;; --- video callback ---------------------------------------------------------
;; The framebuffer is the current frame, decoded to a flat RGB byte-array
;; (3*w*h bytes). The decode happens here, inside the callback, because the
;; core's `data` pointer is only valid for the duration of the call.
(def framebuffer (atom nil))

(defn video-refresh
  "retro_video_refresh_t: void (*)(const void *data, unsigned width,
  unsigned height, size_t pitch)."
  [data width height pitch]
  (cond
    ;; HW core finished a frame: RETRO_HW_FRAME_BUFFER_VALID ((void*)-1). No
    ;; software framebuffer to decode; the GL sink swaps its own back buffer
    ;; in sink-present!.
    (= data RETRO-HW-FRAME-BUFFER-VALID)
    (log "[video] HW frame (swap)")

    (or (nil? data) (ffi/null? data))
    ;; NULL data = the core duplicated the previous frame (we answered
    ;; GET_CAN_DUPE true). Keep the framebuffer as-is; reading address 0
    ;; would segfault the process.
    (log "[video] NULL frame (dupe)" width "x" height)

    :else
    (let [bpp (case @pixel-format 1 4 2)
          rowbytes (* width bpp)
          fmt @pixel-format
          rgb (byte-array (* 3 width height))]
    (dotimes [row height]
      (let [rowdata (ffi/read-array data :uint8 rowbytes (* row pitch))]
        (dotimes [col width]
          (let [[r g b] (decode-pixel fmt bpp rowdata col)
                i (* 3 (+ (* row width) col))]
            (aset rgb i r)
            (aset rgb (+ i 1) g)
            (aset rgb (+ i 2) b)))))
    (reset! framebuffer {:width width :height height :rgb rgb}))))

(def video-cb
  (ffi/foreign-callable video-refresh [:pointer :uint :uint :ulong] :void :collect-safe))

;; --- input callbacks --------------------------------------------------------
;; The frontend owns the live button set; retro_input_state reports it to the
;; core on demand. libretro.tui (or any other input source) resets/adds ids.
(def keys-down (atom #{}))

(defn input-poll [] nil)
(def input-poll-cb
  (ffi/foreign-callable input-poll [] :void :collect-safe))

(defn input-state
  "retro_input_state_t: int16_t (*)(port, device, index, id)."
  [port device _index id]
  (if (and (zero? port) (= device RETRO-DEVICE-JOYPAD) (contains? @keys-down id))
    1
    0))
(def input-state-cb
  (ffi/foreign-callable input-state [:uint :uint :uint :uint] :int16 :collect-safe))

;; --- audio callbacks --------------------------------------------------------
;; No sound device on this host, but the path is wired: audio-batch counts the
;; interleaved int16 frames the core pushes. A sink (WAV, or a real device
;; later) consumes the same callback.
(def audio-frames (atom 0))

(defn audio-sample
  "retro_audio_sample_t: void (*)(int16_t left, int16_t right)."
  [_left _right] nil)
(def audio-sample-cb
  (ffi/foreign-callable audio-sample [:int16 :int16] :void :collect-safe))

(defn audio-batch
  "retro_audio_sample_batch_t: size_t (*)(const int16_t *data, size_t frames).
  Return frames to signal the core can advance its ring buffer."
  [_data frames]
  (swap! audio-frames + frames)
  frames)
(def audio-batch-cb
  (ffi/foreign-callable audio-batch [:pointer :ulong] :ulong :collect-safe))

;; --- rumble -----------------------------------------------------------------
;; This host has no rumble motors; GET_RUMBLE_INTERFACE still answers true with
;; a set_rumble_state that always reports false, so cores probing for the
;; interface don't error out.
(defn set-rumble-state
  "retro_set_rumble_state_t: no motors on this host, always false."
  [_port _effect _strength]
  false)
(def set-rumble-state-cb
  (ffi/foreign-callable set-rumble-state [:uint :uint :uint16] :bool :collect-safe))

;; --- loading ----------------------------------------------------------------
(defn build-game-info-ext
  "Allocate a retro_game_info_ext (persistent, caller-owned) describing the ROM
  being loaded: full_path, dir, name (basename minus extension), ext (lowercase
  with dot), and the data buffer when the core was handed bytes. The struct and
  its strings are leaked for the life of the process - one tiny allocation per
  load - because the core may read them any time during retro_load_game."
  [rom-path n data-ptr]
  (let [slash (str/last-index-of rom-path "/")
        dir (if (and slash (pos? slash)) (subs rom-path 0 slash) ".")
        base (if (and slash (< (inc slash) (count rom-path)))
               (subs rom-path (inc slash))
               rom-path)
        dot (str/last-index-of base ".")
        name (if (and dot (pos? dot)) (subs base 0 dot) base)
        ext (if (and dot (pos? dot)) (str/lower-case (subs base dot)) "")
        p (ffi/alloc game-info-ext-t)]
    (ffi/write-field p game-info-ext-t :full-path (ffi/string->ptr rom-path))
    (ffi/write-field p game-info-ext-t :archive-path ffi/null)
    (ffi/write-field p game-info-ext-t :archive-file ffi/null)
    (ffi/write-field p game-info-ext-t :dir (ffi/string->ptr dir))
    (ffi/write-field p game-info-ext-t :name (ffi/string->ptr name))
    (ffi/write-field p game-info-ext-t :ext (ffi/string->ptr ext))
    (ffi/write-field p game-info-ext-t :meta ffi/null)
    (ffi/write-field p game-info-ext-t :data data-ptr)
    (ffi/write-field p game-info-ext-t :size (if (ffi/null? data-ptr) 0 n))
    (ffi/write-field p game-info-ext-t :file-in-archive false)
    (ffi/write-field p game-info-ext-t :persistent-data false)
    p))

(defn load-game
  "retro_load_game(&info). Cores with need_fullpath=false take the ROM bytes
  in memory; need_fullpath=true cores take the path instead. Also publishes a
  retro_game_info_ext answer so GET_GAME_INFO_EXT works during the load."
  [rom-path]
  (let [rom (fs/read-all-bytes rom-path)
        n (count rom)
        need-fullpath (ffi/with-layout [si core/system-info-t]
                        (core-call :get-system-info si)
                        (ffi/read-field si core/system-info-t :need-fullpath))
        call (fn [gi]
               (let [ok (core-call :load-game gi)]
                 (log "retro_load_game:" ok)
                 ok))]
    (if need-fullpath
      (ffi/with-c-string [p rom-path]
        (reset! game-info-ext-answer (build-game-info-ext rom-path n ffi/null))
        (ffi/with-layout [gi core/game-info-t]
          (ffi/write-field gi core/game-info-t :path p)
          (ffi/write-field gi core/game-info-t :data ffi/null)
          (ffi/write-field gi core/game-info-t :size n)
          (ffi/write-field gi core/game-info-t :meta ffi/null)
          (call gi)))
      ;; libretro.h: "It is preferable to set path even when need_fullpath
      ;; is false" - cores like stella still build an FSNode from path during
      ;; createConsole, so pass the path alongside the in-memory data.
      (ffi/with-c-string [p rom-path]
        (ffi/with-alloc [buf n]
          (ffi/write-array buf rom)
          (reset! game-info-ext-answer (build-game-info-ext rom-path n buf))
          (ffi/with-layout [gi core/game-info-t]
            (ffi/write-field gi core/game-info-t :path p)
            (ffi/write-field gi core/game-info-t :data buf)
            (ffi/write-field gi core/game-info-t :size n)
            (ffi/write-field gi core/game-info-t :meta ffi/null)
            (call gi)))))))

(defn load-game-special
  "retro_load_game_special(game_type, infos): load a subsystem/multi-file game
  from one or more retro_game_info. infos is a seq of {:path <path>} maps, each
  built into a retro_game_info with the same need_fullpath rules as load-game."
  [game-type infos]
  (let [infos (vec infos)
        n (count infos)
        roms (mapv fs/read-all-bytes (map :path infos))
        need-fullpath (ffi/with-layout [si core/system-info-t]
                        (core-call :get-system-info si)
                        (ffi/read-field si core/system-info-t :need-fullpath))
        gi-size (ffi/layout-size core/game-info-t)
        buf (ffi/alloc (* gi-size n))
        owned (atom [])]
    (try
      (dotimes [i n]
        (let [gi (ffi/slice buf (* i gi-size))
              rom (nth roms i)
              path (:path (nth infos i))]
          (if need-fullpath
            (do (ffi/write-field gi core/game-info-t :path (ffi/string->ptr path))
                (ffi/write-field gi core/game-info-t :data ffi/null)
                (ffi/write-field gi core/game-info-t :size (count rom))
                (ffi/write-field gi core/game-info-t :meta ffi/null))
            (let [b (ffi/alloc (count rom))]
              (swap! owned conj b)
              (ffi/write-array b rom)
              (ffi/write-field gi core/game-info-t :path ffi/null)
              (ffi/write-field gi core/game-info-t :data b)
              (ffi/write-field gi core/game-info-t :size (count rom))
              (ffi/write-field gi core/game-info-t :meta ffi/null)))))
      (let [ok (core-call :load-game-special game-type buf n)]
        (log "retro_load_game_special:" ok)
        ok)
      (finally
        (doseq [b @owned] (ffi/free b))
        (ffi/free buf)))))

;; --- system AV info ---------------------------------------------------------
;; struct retro_system_av_info { retro_game_geometry geometry; retro_system_timing timing; }
;; geometry: u32 base_width/height/max_width/max_height + float aspect_ratio (20 bytes, 4-aligned)
;; timing:   double fps, double sample_rate (8-aligned, so placed at offset 24)
(def av-info-t
  (ffi/layout [:struct [[:base-width :uint]
                        [:base-height :uint]
                        [:max-width :uint]
                        [:max-height :uint]
                        [:aspect-ratio :float]
                        [:fps :double]
                        [:sample-rate :double]]]))

(defn read-av-info
  "retro_get_system_av_info(&info) as a map; fps and sample-rate are doubles."
  []
  (ffi/with-layout [av av-info-t]
    (core-call :get-av-info av)
    {:base-width   (ffi/read-field av av-info-t :base-width)
     :base-height  (ffi/read-field av av-info-t :base-height)
     :max-width    (ffi/read-field av av-info-t :max-width)
     :max-height   (ffi/read-field av av-info-t :max-height)
     :aspect-ratio (ffi/read-field av av-info-t :aspect-ratio)
     :fps          (ffi/read-field av av-info-t :fps)
     :sample-rate  (ffi/read-field av av-info-t :sample-rate)}))

;; --- reset / save-state ------------------------------------------------------
(defn reset-core!
  "retro_reset: hard-reset the current game (keeps the loaded ROM)."
  []
  (core-call :reset)
  (log "retro_reset done"))

(defn save-state
  "retro_serialize_size + retro_serialize into a byte-array; nil when the core
  does not support serialization (size 0) or serialize returns false."
  []
  (let [n (core-call :serialize-size)]
    (when (pos? n)
      (ffi/with-alloc [buf n]
        (when (core-call :serialize buf n)
          (ffi/read-array buf :uint8 n))))))

(defn load-state
  "retro_unserialize from a byte-array captured by save-state; truthy on success."
  [bytes]
  (let [n (count bytes)]
    (ffi/with-alloc [buf n]
      (ffi/write-array buf bytes)
      (core-call :unserialize buf n))))

(defn read-memory
  "retro_get_memory_size + retro_get_memory_data for a RETRO_MEMORY_* id into a
  byte-array; nil when the core has no such memory block."
  [id]
  (let [n (core-call :get-memory-size id)]
    (when (pos? n)
      (let [p (core-call :get-memory-data id)]
        (when (and p (not (zero? p)))
          (ffi/read-array p :uint8 n))))))

;; --- video sink protocol: one emulation loop, N sinks chosen at runtime.
;; A sink acquires its display before retro_load_game (sink-start!), shows each
;; frame (sink-present!), pumps input/events to stay alive (sink-poll!), and
;; releases the display after retro_unload_game (sink-stop!). Software cores
;; hand decoded RGB to sink-present!; hardware cores draw into the sink's own
;; GL context and pass nil.
(defprotocol VideoSink
  (sink-start! [sink]    "Acquire the display before retro_load_game; nil or throw.")
  (sink-present! [sink frame i] "Show frame i. frame is decoded RGB for software cores, nil for HW cores.")
  (sink-poll! [sink]     "Pump input/events for live sinks; truthy = keep running.")
  (sink-stop! [sink]     "Release the display after retro_unload_game.")
  (sink-hw-render! [sink cb] "Fill the retro_hw_render_callback layout for SET_HW_RENDER; truthy = supported.")
  (sink-frame-begin! [sink] "Make the GL context current before each retro_run; no-op for software sinks."))

;; --- lifecycle --------------------------------------------------------------
(def callbacks
  [environment-cb video-cb audio-sample-cb audio-batch-cb input-poll-cb input-state-cb shim-log-cb plain-core-log-cb])

(defn start-core!
  "Register callbacks, retro_init, start the sink. Shared by setup! and the
  content-less path. core-entry is a cores registry map; rom is the content
  path (nil for content-less cores)."
  [core-entry rom sink]
  (reset! current-core (cores/load-core-entry core-entry))
  (reset! hw-render-sink nil)
  (reset! hw-active false)
  (reset! screen-rotation 0)
  (reset! shutdown-requested false)
  (reset! core-geometry nil)
  (reset! current-rom-path rom)
  (call-with-core-output-quiet
    (fn []
      (sink-start! sink)
      (core-call :set-environment environment-cb)
      (core-call :set-video-refresh video-cb)
      (core-call :set-audio-sample audio-sample-cb)
      (core-call :set-audio-sample-batch audio-batch-cb)
      (core-call :set-input-poll input-poll-cb)
      (core-call :set-input-state input-state-cb)
      (core-call :init))))

(defn setup!
  "Acquire the sink's display, pick the core for the ROM (or use entry),
  register callbacks, retro_init, load. Returns load-game's bool."
  ([rom sink] (setup! rom sink (cores/core-for-rom rom)))
  ([rom sink entry]
   (start-core! entry rom sink)
   (load-game rom)))

(defn setup-no-game!
  "Like setup!, but for content-less cores (SET_SUPPORT_NO_GAME): init +
  callbacks, no retro_load_game. Returns true."
  [entry sink]
  (start-core! entry nil sink)
  true)

(defn setup-special!
  "Like setup!, but loads a subsystem/multi-file game: start the core, then
  retro_load_game_special(game-type, infos). Returns load-game-special's bool."
  [game-type roms sink entry]
  (start-core! entry (first roms) sink)
  (load-game-special game-type (map (fn [p] {:path p}) roms)))

(defn teardown!
  "Unload the game, deinit the core, free the callables, release the sink.
  Safe to call once."
  [sink]
  (call-with-core-output-quiet
    (fn []
      ;; Content-less cores (setup-no-game!) never loaded a game; some crash
      ;; on retro_unload_game with no loaded content, so skip it then.
      (when @current-rom-path
        (core-call :unload-game))
      (core-call :deinit)))
  (doseq [cb callbacks]
    (ffi/free-callable cb))
  (log "[audio] frames pushed:" @audio-frames)
  (sink-stop! sink)
  nil)

;; --- frame pump -------------------------------------------------------------
(defn run-frames!
  "Drive retro_run through a VideoSink. With n, run exactly n frames
  (headless); without n, run until (sink-poll! sink) is falsy (live)."
  [sink n]
  (if n
    (dotimes [i n]
      (sink-frame-begin! sink)
      (core-call :run)
      (sink-present! sink @framebuffer i))
    (loop [i 0]
      (when (and (sink-poll! sink) (not @shutdown-requested))
        (sink-frame-begin! sink)
        (core-call :run)
        (sink-present! sink @framebuffer i)
        (recur (inc i))))))

;; --- PPM sink --------------------------------------------------------------
(defn write-ppm
  "Decode the captured frame into a binary P6 PPM at path."
  [frame path]
  (when-not frame
    (throw (ex-info "no frame captured" {})))
  (let [{:keys [width height rgb]} frame
        hdr (bytes (map int (str "P6\n" width " " height "\n255\n")))
        out (byte-array (+ (count hdr) (count rgb)))]
    (dotimes [i (count hdr)] (aset out i (aget hdr i)))
    (dotimes [i (count rgb)] (aset out (+ (count hdr) i) (aget rgb i)))
    (fs/write-bytes path out)
    (log "wrote" path (str width "x" height))))

(defrecord PPMSink [path]
  VideoSink
  (sink-start! [_] nil)
  (sink-present! [_ _ _] nil)
  (sink-poll! [_] true)
  (sink-stop! [_] (when @framebuffer (write-ppm @framebuffer path)))
  (sink-hw-render! [_ _] nil)
  (sink-frame-begin! [_] nil))

;; --- main -------------------------------------------------------------------
(defn print-usage
  "Print jolt play usage to stdout and exit with code."
  [code]
  (doseq [line ["jolt play - load a ROM and run frames into a PPM framebuffer"
                ""
                "Usage:"
                "  jolt play -- <rom> [frames]"
                "  jolt play --core <id> -- <rom> [frames]"
                "  jolt play --core <id> --no-game [frames]"
                "  jolt play --core <id> --subsystem <type> -- <rom1> <rom2>"
                "  jolt play -- --help"
                ""
                "Arguments:"
                "  <rom>      path to a ROM file (core auto-selected by extension)"
                "  [frames]   frames to run headless (default 180)"
                "  --core id  force a core by registry id (info lists them)"
                "  --no-game  content-less core: no ROM, needs --core"
                "  --subsystem <type>  load a multi-file/subsystem game (needs --core)"
                ""
                "The last frame is dumped to frame.ppm as a binary P6 PPM."
                ""
                "Related tasks:"
                "  jolt play-tui -- <rom>   live terminal frontend"
                "  jolt play-gl  -- <rom>   Gtk3 window frontend"
                "  jolt info                core system info (one or all)"
                "  jolt info flycast        info for one core by id"
                "  jolt cores-list          .so filenames (install.sh uses this)"]]
    (println line))
  (flush)
  (System/exit code))

(defn -main
  [& args]
  (let [{:keys [core-id no-game subsystem help positional]}
        (loop [a (vec args) opts {:core-id nil :no-game false :subsystem nil :positional []}]
          (if (empty? a)
            opts
            (case (first a)
              "--core" (recur (subvec a 2) (assoc opts :core-id (keyword (second a))))
              "--no-game" (recur (subvec a 1) (assoc opts :no-game true))
              "--subsystem" (recur (subvec a 2) (assoc opts :subsystem (second a)))
              ("-h" "--help") (recur (subvec a 1) (assoc opts :help true))
              (recur (subvec a 1) (update opts :positional conj (first a))))))
        subsystem-id (when subsystem (parse-long subsystem))
        rom (first positional)
        frames (or (some-> (second positional) parse-long) 180)]
    (when (or help (and (nil? rom) (not no-game)))
      (print-usage (if help 0 1)))
    (when (and rom (str/starts-with? rom "-"))
      (log "jolt play: unknown option" rom)
      (print-usage 1))
    (when (and subsystem (not (integer? subsystem-id)))
      (log "jolt play: --subsystem needs a numeric game type, got" subsystem)
      (print-usage 1))
    (when (and subsystem (not core-id))
      (log "jolt play: --subsystem needs --core <id>")
      (print-usage 1))
    (let [entry (when core-id
                  (or (cores/core-by-id core-id)
                      (do (println "unknown core:" core-id)
                          (println "registered:" (mapv :id cores/cores))
                          (System/exit 1))))
          sink (->PPMSink "frame.ppm")]
      (cond
        no-game
        (do (setup-no-game! entry sink)
            (run-frames! sink frames)
            (log "RUN OK"))

        subsystem
        (if (setup-special! subsystem-id positional sink entry)
          (do (run-frames! sink frames)
              (log "RUN OK"))
          (log "load failed"))

        :else
        (if (if entry
              (setup! rom sink entry)
              (setup! rom sink))
          (do (run-frames! sink frames)
              (log "RUN OK"))
          (log "load failed")))
      (teardown! sink))))