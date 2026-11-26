;; One map per core, each key a callable for one retro_* entry point, so
;; the engine (libretro.run) is core-agnostic. The DECLARED :jolt/native core
;; (gambatte, from deps.edn) is reached through libretro.core's defcfns, which
;; resolve against that handle. Any other core is loaded at RUNTIME with
;; ffi/load-library and its symbols are reached with ffi/find-symbol + ffi/
;; pointer-fn - defcfn binds by symbol NAME, so two cores exporting the same
;; retro_* symbols cannot both be declared.
;;
;; Key set: :api-version :set-environment :set-video-refresh :set-audio-sample
;; :set-audio-sample-batch :set-input-poll :set-input-state :init :deinit
;; :get-system-info :get-av-info :load-game :run :unload-game
(ns libretro.cores
  (:require [jolt.ffi :as ffi]
            [libretro.core :as core]))

;; --- the declared core (gambatte) -------------------------------------------
(def declared-core
  {:api-version            core/retro-api-version
   :set-environment        core/retro-set-environment
   :set-video-refresh      core/retro-set-video-refresh
   :set-audio-sample       core/retro-set-audio-sample
   :set-audio-sample-batch core/retro-set-audio-sample-batch
   :set-input-poll         core/retro-set-input-poll
   :set-input-state        core/retro-set-input-state
   :init                   core/retro-init
   :deinit                 core/retro-deinit
   :get-system-info        core/retro-get-system-info
   :get-av-info            core/retro-get-system-av-info
   :load-game              core/retro-load-game
   :run                    core/retro-run
   :unload-game            core/retro-unload-game})

;; --- a runtime core (quicknes) ---------------------------------------------
(def quicknes-path
  "/home/jm/projects/jolt/jolt-libretro/cores/quicknes_libretro.so")

(defn load-quicknes
  "dlopen the quicknes core and bind each retro_* symbol into a core map.
  ffi/load-library answers {:path ...} (not a raw handle); ffi/find-symbol
  takes that map. The signature literals mirror libretro.core's defcfns (incl.
  :blocking on load-game and run, which call back into jolt)."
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
