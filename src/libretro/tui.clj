;; Live terminal frontend for jolt-libretro: render the framebuffer as
;; truecolor ANSI half-blocks (U+2580, fg=top pixel, bg=bottom pixel), read
;; keys in raw mode, and pace to the core's fps.
;;
;;   jolt play-tui -- <rom>                 ; live, run it in a terminal
;;   jolt play-tui -- <rom> --headless N    ; N frames of ANSI to stdout
;;   jolt play-tui -- <rom> --scale 2       ; force a 2x downsample
;;
;; Zero new native deps: jolt.host already ships raw mode (term-raw!/
;; term-cooked!), the terminal size, and non-blocking key reads
;; (term-read-char false); jolt.line-editor's decode-key is reused for escape
;; sequences. The only FFI here is the core surface in libretro.core.
(ns libretro.tui
  (:require [jolt.ffi :as ffi]
            [jolt.host :as host]
            [jolt.line-editor :as le]
            [libretro.core :as core]
            [libretro.run :as run]))

;; --- scale ------------------------------------------------------------------
(defn choose-scale
  "Smallest power-of-two scale s.t. the half-block grid (w/s) x (h/2s) fits
  cols x rows. Half-block cells are square, so a uniform scale keeps aspect."
  [w h cols rows]
  (loop [s 1]
    (if (and (<= (quot w s) cols)
             (<= (quot h (* 2 s)) (dec rows)))
      s
      (recur (* 2 s)))))

;; --- render -----------------------------------------------------------------
(defn render
  "The frame as an ANSI string: hide cursor, home, truecolor half-blocks with
  run-length color changes, reset + show cursor."
  [{:keys [width height rgb]} scale]
  (let [gw (quot width scale)
        gh (quot height (* 2 scale))
        total (* gw gh)
        sb (StringBuilder.)]
    (.append sb "\u001b[?25l\u001b[H")
    (when (pos? total)
      (loop [k 0 fr -1 fg -1 fb -1 br -1 bg -1 bb -1]
        (if (< k total)
          (let [r (quot k gw)
                c (mod k gw)
                y0 (* 2 r scale)
                x (* c scale)
                i (* 3 (+ (* y0 width) x))
                j (* 3 (+ (* (+ y0 scale) width) x))
                tr (bit-and (aget rgb i) 255)  tg (bit-and (aget rgb (+ i 1)) 255)  tb (bit-and (aget rgb (+ i 2)) 255)
                bbr (bit-and (aget rgb j) 255) bbg (bit-and (aget rgb (+ j 1)) 255) bbb (bit-and (aget rgb (+ j 2)) 255)]
            (when (or (not= tr fr) (not= tg fg) (not= tb fb))
              (.append sb "\u001b[38;2;") (.append sb (str tr)) (.append sb ";")
              (.append sb (str tg)) (.append sb ";") (.append sb (str tb)) (.append sb "m"))
            (when (or (not= bbr br) (not= bbg bg) (not= bbb bb))
              (.append sb "\u001b[48;2;") (.append sb (str bbr)) (.append sb ";")
              (.append sb (str bbg)) (.append sb ";") (.append sb (str bbb)) (.append sb "m"))
            (.append sb "\u2580")
            (when (= c (dec gw)) (.append sb "\r\n"))
            (recur (inc k) tr tg tb bbr bbg bbb)))))
    (.append sb "\u001b[0m\u001b[?25h")
    (str sb)))

;; --- output -----------------------------------------------------------------
(ffi/defcfn c-write "write" [:int :pointer :ulong] :long)

(defn write-stdout!
  "Write the frame string's UTF-8 bytes to fd 1 in one bulk write(2) instead of
  host/term-write!'s one-FFI-call-per-character path. A blocking write to a tty
  in raw mode completes in full (no EINTR: SIGWINCH only sets a flag), and the
  whole frame is redrawn next frame, so a would-be partial write is invisible."
  [s]
  (let [b (bytes s)
        n (count b)]
    (when (pos? n)
      (ffi/with-alloc [buf n]
        (ffi/write-array buf b)
        (c-write 1 buf n)))))

;; --- input ------------------------------------------------------------------
(def pending (atom clojure.lang.PersistentQueue/EMPTY))
(def press-times (atom {}))          ; joypad id -> nanoTime of last press
(def ^:const TTL-NS (* 130 1000000)) ; a tap lasts 130ms; hold auto-repeats
(def quit? (atom false))

(defn drain-input!
  "Pull every key byte the terminal has ready into pending (non-blocking).
  term-read-char answers false when nothing is waiting and nil on EOF; stop
  on both, queue only real input."
  []
  (loop []
    (let [c (host/term-read-char false)]
      (cond
        (nil? c) nil
        (false? c) nil
        :else (do (swap! pending conj c) (recur))))))

(defn pop-char
  "decode-key's next-char: pop from pending. The blocking arg is ignored -
  drain-input! has already gathered whatever arrived as one read."
  [& _]
  (let [c (peek @pending)]
    (when (some? c)
      (swap! pending pop)
      c)))

(defn press!
  [id]
  (swap! press-times assoc id (System/nanoTime)))

(defn refresh-keys!
  "Set run/keys-down to the ids pressed within TTL-NS (auto-repeat keeps a
  held key fresh; a tap expires after 130ms)."
  []
  (let [now (System/nanoTime)]
    (reset! run/keys-down
      (into #{} (keep (fn [[id t]] (when (< (- now t) TTL-NS) id))) @press-times))))

(defn handle-key!
  [k]
  (cond
    (= k :up)        (press! run/JOYPAD-UP)
    (= k :down)      (press! run/JOYPAD-DOWN)
    (= k :left)      (press! run/JOYPAD-LEFT)
    (= k :right)     (press! run/JOYPAD-RIGHT)
    (= k :enter)     (press! run/JOYPAD-START)
    (= k :backspace) (press! run/JOYPAD-SELECT)

    (and (vector? k) (= :char (first k)))
    (case (second k)
      \z (press! run/JOYPAD-B)
      \x (press! run/JOYPAD-A)
      \a (press! run/JOYPAD-B)
      \s (press! run/JOYPAD-A)
      \r (run/reset-core!)
      \q (reset! quit? true)
      nil)

    (or (= k :interrupt) (= k :eof)) (reset! quit? true)
    :else nil))

(defn process-keys!
  "Decode every queued key into button presses."
  []
  (loop []
    (let [k (le/decode-key pop-char)]
      (when (not= k :eof)
        (handle-key! k)
        (recur)))))

;; --- main -------------------------------------------------------------------
(defn frame-string!
  "Render the current framebuffer to an ANSI string. Live sinks scale to the
  terminal; headless sinks render at forced-scale (default 1)."
  [forced-scale headless?]
  (let [f @run/framebuffer]
    (when f
      (let [scale (cond
                    forced-scale forced-scale
                    headless?     1
                    :else         (let [[rows cols] (if (host/term-open?) (host/term-size) [24 80])
                                         cols (if (< cols 20) 80 cols)
                                         rows (if (< rows 5) 24 rows)]
                                    (choose-scale (:width f) (:height f) cols rows)))]
        (render f scale)))))

;; --- sink -------------------------------------------------------------------
(defrecord TUISink [forced-scale headless? frame-ms prev]
  run/VideoSink
  (run/sink-start! [this]
    (reset! quit? false)
    (when-not (:headless? this)
      (host/term-raw!))
    (reset! (:prev this) (System/nanoTime)))
  (run/sink-present! [this _ _]
    (when-let [s (frame-string! (:forced-scale this) (:headless? this))]
      (write-stdout! s)))
  (run/sink-poll! [this]
    (drain-input!)
    (process-keys!)
    (refresh-keys!)
    (let [now (System/nanoTime)
          target (+ @(:prev this) (* @(:frame-ms this) 1000000))
          wait-ms (quot (- target now) 1000000)]
      (when (pos? wait-ms) (Thread/sleep wait-ms))
      (reset! (:prev this) (if (pos? wait-ms) target now)))
    (not @quit?))
  (run/sink-stop! [this]
    (when-not (:headless? this)
      (host/term-write! "\u001b[0m\r\n")
      (host/term-flush!)
      (host/term-cooked!)))
  (run/sink-hw-render! [_ _] nil)
  (run/sink-frame-begin! [_] nil))

(defn -main
  [& args]
  (let [rom (first args)
        rest-args (vec (rest args))
        arg-after (fn [flag]
                    (let [i (.indexOf rest-args flag)]
                      (when (and (not (neg? i)) (< (inc i) (count rest-args)))
                        (nth rest-args (inc i)))))
        headless? (boolean (some #{"--headless"} rest-args))
        frames (or (some-> (arg-after "--headless") parse-long) 1)
        forced-scale (some-> (arg-after "--scale") parse-long)
        sink (->TUISink forced-scale headless? (atom 16) (atom 0))]
    (when-not rom
      (run/log "usage: jolt play-tui -- <rom> [--headless N] [--scale S]")
      (System/exit 1))
    (when (and (not headless?) (not (host/term-open?)))
      (run/log "no terminal: run play-tui in a TTY, or pass --headless N")
      (System/exit 1))
    (if-not (run/setup! rom sink)
      (do (run/log "load failed")
          (System/exit 1))
      (try
        (let [av (run/read-av-info)
              fps (or (:fps av) 60.0)
              frame-ms (long (/ 1000.0 (max 1.0 (double fps))))]
          (run/log "[av] fps" fps "sample-rate" (:sample-rate av) "geometry"
                   (:base-width av) "x" (:base-height av))
          (reset! (:frame-ms sink) frame-ms)
          (run/run-frames! sink (when headless? frames)))
        (finally (run/teardown! sink))))
    (run/log "TUI OK")))