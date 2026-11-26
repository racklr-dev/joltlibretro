(ns libretro.core
  "Struct layouts for the libretro core surface, shared by every runtime core.

  Cores are dlopen'd at runtime by libretro.cores/load-core; this namespace
  has no defcfn, so it binds no particular .so and the repo has no
  machine-local paths (no :jolt/native entry in deps.edn)."
  (:require [jolt.ffi :as ffi]))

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
  "retro_get_system_info(&info) into a fresh layout via the loaded core's
  :get-system-info fn, returned as a map."
  [get-system-info]
  (ffi/with-layout [info system-info-t]
    (get-system-info info)
    {:library-name     (read-str-field info :library-name)
     :library-version  (read-str-field info :library-version)
     :valid-extensions (read-str-field info :valid-extensions)
     :need-fullpath    (ffi/read-field info system-info-t :need-fullpath)
     :block-extract    (ffi/read-field info system-info-t :block-extract)}))
