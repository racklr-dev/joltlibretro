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
(def ^:const RETRO-ENVIRONMENT-SET-MEMORY-MAPS 65636)
;; 81 | RETRO_ENVIRONMENT_EXPERIMENTAL (0x10000)
(def ^:const RETRO-ENVIRONMENT-GET-TARGET-SAMPLE-RATE 65617)
(def ^:const TARGET-SAMPLE-RATE 48000)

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

;; --- environment callback ---------------------------------------------------
(declare sink-hw-render! sink-frame-begin!)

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

;; --- loading ----------------------------------------------------------------
(defn load-game
  "retro_load_game(&info). Cores with need_fullpath=false take the ROM bytes
  in memory; need_fullpath=true cores take the path instead."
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
        (ffi/with-layout [gi core/game-info-t]
          (ffi/write-field gi core/game-info-t :path p)
          (ffi/write-field gi core/game-info-t :data ffi/null)
          (ffi/write-field gi core/game-info-t :size n)
          (ffi/write-field gi core/game-info-t :meta ffi/null)
          (call gi)))
      (ffi/with-alloc [buf n]
        (ffi/write-array buf rom)
        (ffi/with-layout [gi core/game-info-t]
          (ffi/write-field gi core/game-info-t :path ffi/null)
          (ffi/write-field gi core/game-info-t :data buf)
          (ffi/write-field gi core/game-info-t :size n)
          (ffi/write-field gi core/game-info-t :meta ffi/null)
          (call gi))))))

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

(defn setup!
  "Acquire the sink's display, pick the core for the ROM, register callbacks,
  retro_init, load. Returns load-game's bool."
  [rom sink]
  (reset! current-core (cores/load-core-entry (cores/core-for-rom rom)))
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
      (core-call :init)
      (load-game rom))))

(defn teardown!
  "Unload the game, deinit the core, free the callables, release the sink.
  Safe to call once."
  [sink]
  (call-with-core-output-quiet
    (fn []
      (core-call :unload-game)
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
                "  jolt play -- --help"
                ""
                "Arguments:"
                "  <rom>      path to a ROM file (core auto-selected by extension)"
                "  [frames]   frames to run headless (default 180)"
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
  (let [rom (first args)]
    (when (or (nil? rom) (#{"-h" "--help"} rom))
      (print-usage (if (nil? rom) 1 0)))
    (when (str/starts-with? rom "-")
      (log "jolt play: unknown option" rom)
      (print-usage 1))
    (let [frames (or (some-> (second args) parse-long) 180)
          sink (->PPMSink "frame.ppm")]
      (if (setup! rom sink)
        (do (run-frames! sink frames)
            (log "RUN OK"))
        (log "load failed"))
      (teardown! sink))))