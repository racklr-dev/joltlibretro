;; One map per core, each key a callable for one retro_* entry point, so
;; the engine (libretro.run) is core-agnostic. Every core is dlopen'd at
;; RUNTIME by load-core: defcfn binds a symbol by NAME, so two cores exporting
;; the same retro_* symbols cannot both be declared - runtime loading keeps the
;; repo portable (no :jolt/native entry, no machine-local paths).
;;
;; Key set: :api-version :set-environment :set-video-refresh :set-audio-sample
;; :set-audio-sample-batch :set-input-poll :set-input-state :init :deinit
;; :get-system-info :get-av-info :load-game :run :unload-game
(ns libretro.cores
  (:require [jolt.ffi :as ffi]
            [libretro.core :as core]))

;; --- core location ----------------------------------------------------------
;; All paths resolve from JOLT_LIBRETRO_HOME (exported by run.sh / install.sh
;; as the repo root), falling back to the current directory for direct runs.
(def repo-home
  (or (System/getenv "JOLT_LIBRETRO_HOME")
      (System/getProperty "user.dir")))

(defn core-path
  "Absolute path to a core .so inside <repo>/cores/."
  [filename]
  (str repo-home "/cores/" filename))

(def gambatte-path (core-path "gambatte_libretro.so"))
(def quicknes-path (core-path "quicknes_libretro.so"))
(def flycast-path (core-path "flycast_libretro.so"))

;; --- load-core --------------------------------------------------------------
(defn load-core
  "dlopen a libretro core and bind each retro_* symbol into a core map.
  ffi/load-library answers {:path ...} (not a raw handle); ffi/find-symbol
  takes that map. The signature literals are the libretro ABI (incl. :blocking
  on load-game and run, which call back into jolt)."
  [path]
  (let [lib (ffi/load-library path)
        s (fn [name]
            (let [p (ffi/find-symbol lib name)]
              (when-not p
                (throw (ex-info "symbol not found in core" {:path path :symbol name})))
              p))]
    {:path (:path lib)
     :api-version
     (let [f (ffi/pointer-fn [] :uint)]
       (fn [] (f (s "retro_api_version"))))
     :set-environment
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_environment") a)))
     :set-video-refresh
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_video_refresh") a)))
     :set-audio-sample
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_audio_sample") a)))
     :set-audio-sample-batch
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_audio_sample_batch") a)))
     :set-input-poll
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_input_poll") a)))
     :set-input-state
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_set_input_state") a)))
     :init
     (let [f (ffi/pointer-fn [] :void)]
       (fn [] (f (s "retro_init"))))
     :deinit
     (let [f (ffi/pointer-fn [] :void)]
       (fn [] (f (s "retro_deinit"))))
     :get-system-info
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_get_system_info") a)))
     :get-av-info
     (let [f (ffi/pointer-fn [:pointer] :void)]
       (fn [a] (f (s "retro_get_system_av_info") a)))
     :load-game
     (let [f (ffi/pointer-fn [:pointer] :bool :blocking)]
       (fn [a] (f (s "retro_load_game") a)))
     :run
     (let [f (ffi/pointer-fn [] :void :blocking)]
       (fn [] (f (s "retro_run"))))
     :unload-game
     (let [f (ffi/pointer-fn [] :void)]
       (fn [] (f (s "retro_unload_game"))))}))

(defn load-gambatte
  "dlopen the gambatte core (Game Boy / Color) into a core map."
  []
  (load-core gambatte-path))

(defn load-quicknes
  "dlopen the quicknes core (NES) into a core map."
  []
  (load-core quicknes-path))

(defn load-flycast
  "dlopen the flycast core (Dreamcast / NAOMI / Atomiswave) into a core map."
  []
  (load-core flycast-path))
