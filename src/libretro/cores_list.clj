;; Print each registered core's .so filename, one per line. install.sh and
;; jolt-play loop over this so their fetch/check lists stay in sync with the
;; registry - no hand-maintained shell list.
;;
;;   jolt cores-list
(ns libretro.cores-list
  (:require [libretro.cores :as cores]))

(defn -main
  [& _]
  (doseq [e cores/cores]
    (println (:so e))))