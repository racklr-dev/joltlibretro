;; Load the flycast core, answer its init-time environment command storm via
;; the full run/environment callback, and read its system info - no ROM, no
;; frames, no GL window.
;;
;;   jolt flycast-smoke
;;
;; Proves dlopen of a real GL HW core, and that the environment callback
;; survives GET_SYSTEM_DIRECTORY / SET_VARIABLES / GET_VARIABLE /
;; GET_LOG_INTERFACE / SET_SUPPORT_NO_GAME before retro_load_game.
(ns libretro.flycast-smoke
  (:require [jolt.ffi :as ffi]
            [libretro.core :as core]
            [libretro.cores :as cores]
            [libretro.run :as run]))

(defn -main
  [& _]
  (let [c (cores/load-flycast)]
    (println "retro_api_version:" ((:api-version c)))
    ((:set-environment c) run/environment-cb)
    ((:init c))
    (let [info (core/read-system-info (:get-system-info c))]
      (println "library_name:" (:library-name info))
      (println "library_version:" (:library-version info))
      (println "valid_extensions:" (:valid-extensions info))
      (println "need_fullpath:" (:need-fullpath info))
      (println "block_extract:" (:block-extract info)))
    ((:deinit c))
    (ffi/free-callable run/environment-cb)
    (println "FLYCAST SMOKE OK")))