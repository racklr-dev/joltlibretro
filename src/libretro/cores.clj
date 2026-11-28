;; One registry per supported core; load-core dlopens a .so at RUNTIME and
;; binds its retro_* symbols into a core map by NAME, so two cores exporting
;; the same symbols can coexist (they're never both defcfn'd) and the repo
;; stays portable: no :jolt/native entry, no machine-local paths.
;;
;; Every consumer is generic over the registry - core-for-rom (selection),
;; libretro.info (system info sweep), libretro.cores-list (install.sh/jolt-play
;; fetch list). Adding a core = adding one map to `cores` and dropping the .so
;; in cores/; nothing else.
;;
;; Core map keys (from load-core): :api-version :set-environment
;; :set-video-refresh :set-audio-sample :set-audio-sample-batch :set-input-poll
;; :set-input-state :init :deinit :get-system-info :get-av-info :load-game
;; :run :unload-game :reset :set-controller-port-device :serialize-size
;; :serialize :unserialize :cheat-reset :cheat-set :get-region :get-memory-data
;; :get-memory-size :load-game-special
(ns libretro.cores
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]))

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

(def cores
  "One entry per supported core. :so is the .so under cores/, :exts are the
  lowercase ROM extensions the core owns, :default? marks the fallback core
  for unknown extensions. Adding a core = adding one map here."
  [{:id :gambatte :so "gambatte_libretro.so"
    :exts [".gb" ".gbc" ".dmg" ".sgb"] :default? true}
   {:id :quicknes :so "quicknes_libretro.so" :exts [".nes"]}
   {:id :flycast   :so "flycast_libretro.so"
    :exts [".cdi" ".gdi" ".chd" ".cue" ".m3u" ".elf" ".lst"]}
   ;; Lane 3 matrix: one core per system family (snes9x for SNES; bsnes is the
   ;; accuracy fallback). Extensions are the curated, non-ambiguous subset each
   ;; core owns; a `play --core <id>` override bypasses selection entirely, so
   ;; the ambiguous ones (.cue/.bin/.zip) stay off the auto-select table.
   {:id :snes9x :so "snes9x_libretro.so" :exts [".sfc" ".smc" ".fig" ".swc"]}
   {:id :genesis-plus-gx :so "genesis_plus_gx_libretro.so"
    :exts [".md" ".gen" ".smd" ".mdx" ".sg" ".gg" ".sms"]}
   {:id :mgba :so "mgba_libretro.so" :exts [".gba"]}
   {:id :stella :so "stella_libretro.so" :exts [".a26"]}
   {:id :picodrive :so "picodrive_libretro.so" :exts [".32x"]}
   {:id :beetle-psx :so "mednafen_psx_libretro.so" :exts [".pbp" ".ccd" ".toc"]}
   {:id :fbneo :so "fbneo_libretro.so" :exts [".zip" ".7z"]}
   {:id :2048 :so "2048_libretro.so" :exts []}
   {:id :prboom :so "prboom_libretro.so" :exts [".wad" ".iwad"]}
   {:id :sameboy :so "sameboy_libretro.so" :exts []}
   {:id :mupen64plus-next :so "mupen64plus_next_libretro.so" :exts [".n64" ".z64" ".v64"]}
   {:id :dosbox-pure :so "dosbox_pure_libretro.so" :exts [".dosz"]}])

(defn core-by-id
  "Registry entry for a core id keyword, or nil."
  [id]
  (some #(when (= id (:id %)) %) cores))

(defn default-core
  "The :default? entry, else the first."
  []
  (or (some #(when (:default? %) %) cores) (first cores)))

(defn core-for-rom
  "Registry entry for a ROM path by extension; unknown extensions fall back to
  the default core."
  [rom]
  (let [lc (str/lower-case rom)]
    (or (some #(when (some (fn [ext] (str/ends-with? lc ext)) (:exts %)) %)
              cores)
        (default-core))))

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
       (fn [] (f (s "retro_unload_game"))))
     :reset
     (let [f (ffi/pointer-fn [] :void)]
       (fn [] (f (s "retro_reset"))))
     :set-controller-port-device
     (let [f (ffi/pointer-fn [:uint :uint] :void)]
       (fn [port device] (f (s "retro_set_controller_port_device") port device)))
     :serialize-size
     (let [f (ffi/pointer-fn [] :ulong)]
       (fn [] (f (s "retro_serialize_size"))))
     :serialize
     (let [f (ffi/pointer-fn [:pointer :ulong] :bool)]
       (fn [data len] (f (s "retro_serialize") data len)))
     :unserialize
     (let [f (ffi/pointer-fn [:pointer :ulong] :bool)]
       (fn [data len] (f (s "retro_unserialize") data len)))
     :cheat-reset
     (let [f (ffi/pointer-fn [] :void)]
       (fn [] (f (s "retro_cheat_reset"))))
     :cheat-set
     (let [f (ffi/pointer-fn [:uint :bool :pointer] :void)]
       (fn [index enabled code] (f (s "retro_cheat_set") index enabled code)))
     :get-region
     (let [f (ffi/pointer-fn [] :uint)]
       (fn [] (f (s "retro_get_region"))))
     :get-memory-data
     (let [f (ffi/pointer-fn [:uint] :pointer)]
       (fn [id] (f (s "retro_get_memory_data") id)))
     :get-memory-size
     (let [f (ffi/pointer-fn [:uint] :ulong)]
       (fn [id] (f (s "retro_get_memory_size") id)))
     :load-game-special
     (let [f (ffi/pointer-fn [:uint :pointer :ulong] :bool :blocking)]
       (fn [game-type info num-info]
         (f (s "retro_load_game_special") game-type info num-info)))}))

(defn load-core-entry
  "dlopen a registry entry's .so into a core map."
  [entry]
  (load-core (core-path (:so entry))))
