;; Print system info for one or all registered cores - no ROM, no frames, no
;; GL window.
;;
;;   jolt info            sweep every core in the registry
;;   jolt info flycast    just one core, by id
;;
;; Reuses run/environment-cb so each core gets the full environment answers
;; (init-time command storms included). The sweep doubles as the CI self-test:
;; a newly registered core is exercised with zero extra code.
(ns libretro.info
  (:require [jolt.ffi :as ffi]
            [libretro.core :as core]
            [libretro.cores :as cores]
            [libretro.run :as run]))

(defn- info-for
  [entry]
  (let [c (cores/load-core-entry entry)]
    (println (str "== " (name (:id entry)) " (" (:so entry) ") =="))
    (println "  api_version:" ((:api-version c)))
    ((:set-environment c) run/environment-cb)
    ((:init c))
    (let [info (core/read-system-info (:get-system-info c))]
      (println "  library_name:" (:library-name info))
      (println "  library_version:" (:library-version info))
      (println "  valid_extensions:" (:valid-extensions info))
      (println "  need_fullpath:" (:need-fullpath info))
      (println "  block_extract:" (:block-extract info)))
    ((:deinit c))))

(defn -main
  [& args]
  (let [entries (if (seq args)
                  (let [e (cores/core-by-id (keyword (first args)))]
                    (when-not e
                      (println "unknown core:" (first args))
                      (println "registered:" (mapv :id cores/cores))
                      (System/exit 1))
                    [e])
                  cores/cores)]
    (doseq [e entries]
      (try
        (info-for e)
        (catch Throwable t
          (println "  FAILED:" (or (.getMessage t) (str t))))))
    (ffi/free-callable run/environment-cb)
    (println "INFO OK")))