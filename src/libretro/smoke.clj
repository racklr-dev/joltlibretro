;; Load the gambatte core and read its system info - no ROM, no frames.
;;
;;   jolt smoke
;;
;; Proves the FFI plumbing: runtime dlopen via load-core, symbol binding,
;; a by-pointer struct write (retro_get_system_info) and :pointer/:bool field
;; reads, plus a minimal environment callback (the core calls it during
;; retro_init, so it must be registered first or init faults on the NULL fn).
(ns libretro.smoke
  (:require [jolt.ffi :as ffi]
            [libretro.core :as core]
            [libretro.cores :as cores]))

(def ^:const SET-PIXEL-FORMAT 10)
(def ^:const GET-CAN-DUPE 3)

(defn environment
  "Minimal retro_environment_t: answer the two commands gambatte needs even
  before a game is loaded, refuse the rest."
  [cmd data]
  (cond
    (= cmd SET-PIXEL-FORMAT) (do (ffi/read data :uint) true)
    (= cmd GET-CAN-DUPE)     (do (ffi/write data :bool true) true)
    :else false))

(def environment-cb
  (ffi/foreign-callable environment [:uint :pointer] :bool :collect-safe))

(defn -main
  [& _]
  (let [c (cores/load-gambatte)]
    (println "retro_api_version:" ((:api-version c)))

    ((:set-environment c) environment-cb)
    ((:init c))
    (let [info (core/read-system-info (:get-system-info c))]
      (println "library_name:" (:library-name info))
      (println "library_version:" (:library-version info))
      (println "valid_extensions:" (:valid-extensions info))
      (println "need_fullpath:" (:need-fullpath info))
      (println "block_extract:" (:block-extract info)))
    ((:deinit c))
    (ffi/free-callable environment-cb)
    (println "SMOKE OK")))
