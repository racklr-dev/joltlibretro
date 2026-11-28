;; Save-state round-trip proof for Lane 1: retro_serialize_size +
;; retro_serialize + retro_unserialize on a real core.
;;
;;   jolt save-state -- <rom> [n] [m]
;;
;; Runs n frames, serializes, runs m frames (hash A), unserializes, runs m
;; frames again (hash B); A must equal B for a faithful round-trip. Exits 0
;; on PASS, 1 on FAIL.
(ns libretro.savestate
  (:require [libretro.run :as run]))

(defn hash-rgb
  "Cheap deterministic hash of the frame's rgb bytes for equality checks.
  The accumulator is masked to 31 bits each step so it stays a small int."
  [f]
  (let [b (:rgb f)]
    (loop [i 0 h 0]
      (if (< i (alength b))
        (recur (inc i) (bit-and (+ (* h 31) (bit-and (aget b i) 255)) 16r7fffffff))
        h))))

(defn run-n [n] (dotimes [_ n] (run/core-call :run)))

(defrecord NoopSink []
  run/VideoSink
  (run/sink-start! [_] nil)
  (run/sink-present! [_ _ _] nil)
  (run/sink-poll! [_] true)
  (run/sink-stop! [_] nil)
  (run/sink-hw-render! [_ _] nil)
  (run/sink-frame-begin! [_] nil))

(defn -main
  [& args]
  (let [rom (first args)]
    (when-not rom
      (run/log "usage: jolt save-state -- <rom> [n] [m]")
      (System/exit 1))
    (let [n (or (some-> (second args) parse-long) 60)
          m (or (some-> (nth args 2 nil) parse-long) 30)
          sink (->NoopSink)]
      (if-not (run/setup! rom sink)
        (do (run/log "load failed")
            (System/exit 1))
        (try
          (run-n n)
          (let [size (run/core-call :serialize-size)
                state (run/save-state)
                save-ram (run/read-memory run/RETRO-MEMORY-SAVE-RAM)
                h1 (hash-rgb @run/framebuffer)]
            (run-n m)
            (let [h2 (hash-rgb @run/framebuffer)
                  ok (run/load-state state)]
              (run-n m)
              (let [h3 (hash-rgb @run/framebuffer)
                    pass? (and ok (pos? size) (some? state) (= h2 h3))]
                (println "serialize-size" size
                         "state-bytes" (when state (count state)))
                (println "save-ram-bytes" (when save-ram (count save-ram)))
                (println "frame@" n h1 "frame@" (+ n m) h2 "after-load" h3)
                (println (if pass? "PASS" "FAIL"))
                (System/exit (if pass? 0 1)))))
          (finally (run/teardown! sink)))))))
