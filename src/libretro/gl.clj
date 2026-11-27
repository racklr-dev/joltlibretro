;; Gtk3 + GtkGLArea window sink for jolt-libretro: own the GL context the
;; core renders into, upload the decoded software framebuffer as a texture, and
;; draw it as a full-screen quad through a minimal GLSL shader.
;;
;; This is the sink that unlocks hardware cores later (step 3): the GL context
;; exists before retro_load_game because sink-start! runs first in setup!.
;;
;;   jolt play-gl -- <rom> [frames] [--readback path]
;;   xvfb-run -a ./run.sh play-gl -- roms/dmg-acid2.gb 10 --readback frame-gl.ppm
;;
;; GDK on this host only creates CORE-profile GL contexts (>=3.2), so the first
;; slice already uses shaders: gl_VertexID generates the quad with no VBO or
;; attributes, and an empty VAO is bound because core profile requires one. The
;; toolkit libs are dlopen'd at runtime (load-library + find-symbol +
;; pointer-fn), never defcfn'd: no machine-local paths, no :jolt/native dep.
(ns libretro.gl
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]
            [libretro.core :as core]
            [libretro.run :as run]))

;; --- library loading --------------------------------------------------------
(defn try-load [spec]
  (try (ffi/load-library spec) (catch Throwable _ nil)))

(def gtk-lib
  (delay (or (try-load "libgtk-3.so.0")
             (throw (ex-info "libgtk-3.so.0 not loadable; install libgtk-3-0" {})))))

(def gl-lib
  (delay (or (try-load "libGL.so.1")
             (try-load "/usr/lib/x86_64-linux-gnu/libGL.so.1")
             (try-load "/lib/x86_64-linux-gnu/libGL.so.1")
             (throw (ex-info "libGL.so.1 not loadable" {})))))

;; --- symbol binding ---------------------------------------------------------
;; Resolve one C function pointer from a dlopen'd library and wrap it as a jolt
;; fn of the given signature. The pointer is resolved once, at load time, when
;; the delay above forces the library.
(defmacro deflibfn [name libdelay cname argtypes rettype & opts]
  `(def ~name
     (let [p# (ffi/find-symbol @~libdelay ~cname)
           f# (ffi/pointer-fn ~argtypes ~rettype ~@opts)]
       (when-not p#
         (throw (ex-info "symbol not found" {:library ~(str libdelay) :symbol ~cname})))
       (fn [& args#] (apply f# p# args#)))))

;; GTK3 -----------------------------------------------------------------------
(deflibfn gtk-init gtk-lib "gtk_init" [:pointer :pointer] :void)
(deflibfn gtk-window-new gtk-lib "gtk_window_new" [:int] :pointer)
(deflibfn gtk-window-set-default-size gtk-lib "gtk_window_set_default_size" [:pointer :int :int] :void)
(deflibfn gtk-window-resize gtk-lib "gtk_window_resize" [:pointer :int :int] :void)
(deflibfn gtk-window-set-title gtk-lib "gtk_window_set_title" [:pointer :string] :void)
(deflibfn gtk-gl-area-new gtk-lib "gtk_gl_area_new" [] :pointer)
(deflibfn gtk-gl-area-set-required-version gtk-lib "gtk_gl_area_set_required_version" [:pointer :int :int] :void)
(deflibfn gtk-container-add gtk-lib "gtk_container_add" [:pointer :pointer] :void)
(deflibfn gtk-widget-show-all gtk-lib "gtk_widget_show_all" [:pointer] :void :blocking)
(deflibfn gtk-gl-area-make-current gtk-lib "gtk_gl_area_make_current" [:pointer] :void)
(deflibfn gtk-gl-area-queue-render gtk-lib "gtk_gl_area_queue_render" [:pointer] :void)
(deflibfn gtk-gl-area-get-error gtk-lib "gtk_gl_area_get_error" [:pointer] :pointer)
(deflibfn gtk-events-pending gtk-lib "gtk_events_pending" [] :bool)
(deflibfn gtk-main-iteration-do gtk-lib "gtk_main_iteration_do" [:bool] :bool :blocking)
(deflibfn gtk-widget-get-allocated-width gtk-lib "gtk_widget_get_allocated_width" [:pointer] :int)
(deflibfn gtk-widget-get-allocated-height gtk-lib "gtk_widget_get_allocated_height" [:pointer] :int)
(deflibfn gtk-widget-destroy gtk-lib "gtk_widget_destroy" [:pointer] :void :blocking)
(deflibfn g-signal-connect-data gtk-lib "g_signal_connect_data" [:pointer :string :pointer :pointer :pointer :int] :ulong)
(deflibfn g-signal-handler-disconnect gtk-lib "g_signal_handler_disconnect" [:pointer :ulong] :ulong)

;; GL (core profile) ----------------------------------------------------------
(deflibfn gl-get-string gl-lib "glGetString" [:int] :pointer)
(deflibfn gl-get-error gl-lib "glGetError" [] :uint)
(deflibfn gl-gen-textures gl-lib "glGenTextures" [:int :pointer] :void)
(deflibfn gl-bind-texture gl-lib "glBindTexture" [:int :int] :void)
(deflibfn gl-tex-parameteri gl-lib "glTexParameteri" [:int :int :int] :void)
(deflibfn gl-pixel-storei gl-lib "glPixelStorei" [:int :int] :void)
(deflibfn gl-tex-image-2d gl-lib "glTexImage2D" [:int :int :int :int :int :int :int :int :pointer] :void)
(deflibfn gl-tex-sub-image-2d gl-lib "glTexSubImage2D" [:int :int :int :int :int :int :int :int :pointer] :void)
(deflibfn gl-clear-color gl-lib "glClearColor" [:float :float :float :float] :void)
(deflibfn gl-clear gl-lib "glClear" [:int] :void)
(deflibfn gl-viewport gl-lib "glViewport" [:int :int :int :int] :void)
(deflibfn gl-flush gl-lib "glFlush" [] :void)
(deflibfn gl-read-pixels gl-lib "glReadPixels" [:int :int :int :int :int :int :pointer] :void)
(deflibfn gl-read-buffer gl-lib "glReadBuffer" [:int] :void)
(deflibfn gl-create-shader gl-lib "glCreateShader" [:int] :uint)
(deflibfn gl-shader-source gl-lib "glShaderSource" [:int :int :pointer :pointer] :void)
(deflibfn gl-compile-shader gl-lib "glCompileShader" [:int] :void)
(deflibfn gl-get-shaderiv gl-lib "glGetShaderiv" [:int :int :pointer] :void)
(deflibfn gl-get-shader-info-log gl-lib "glGetShaderInfoLog" [:int :int :pointer :pointer] :void)
(deflibfn gl-create-program gl-lib "glCreateProgram" [] :uint)
(deflibfn gl-attach-shader gl-lib "glAttachShader" [:int :int] :void)
(deflibfn gl-link-program gl-lib "glLinkProgram" [:int] :void)
(deflibfn gl-get-programiv gl-lib "glGetProgramiv" [:int :int :pointer] :void)
(deflibfn gl-get-program-info-log gl-lib "glGetProgramInfoLog" [:int :int :pointer :pointer] :void)
(deflibfn gl-use-program gl-lib "glUseProgram" [:int] :void)
(deflibfn gl-delete-shader gl-lib "glDeleteShader" [:int] :void)
(deflibfn gl-gen-vertex-arrays gl-lib "glGenVertexArrays" [:int :pointer] :void)
(deflibfn gl-bind-vertex-array gl-lib "glBindVertexArray" [:int] :void)
(deflibfn gl-get-uniform-location gl-lib "glGetUniformLocation" [:int :string] :int)
(deflibfn gl-uniform-1i gl-lib "glUniform1i" [:int :int] :void)
(deflibfn gl-active-texture gl-lib "glActiveTexture" [:int] :void)
(deflibfn gl-draw-arrays gl-lib "glDrawArrays" [:int :int :int] :void)

;; --- constants --------------------------------------------------------------
(def ^:const GTK-WINDOW-TOPLEVEL 0)

(def ^:const GL-VERSION 0x1F02)
(def ^:const GL-RENDERER 0x1F01)
(def ^:const GL-NO-ERROR 0)
(def ^:const GL-TEXTURE-2D 0x0DE1)
(def ^:const GL-TEXTURE-MIN-FILTER 0x2801)
(def ^:const GL-TEXTURE-MAG-FILTER 0x2800)
(def ^:const GL-NEAREST 0x2600)
(def ^:const GL-UNPACK-ALIGNMENT 0x0CF5)
(def ^:const GL-PACK-ALIGNMENT 0x0D05)
(def ^:const GL-BACK 0x0405)
(def ^:const GL-RGB 0x1907)
(def ^:const GL-RGB8 0x8051)
(def ^:const GL-UNSIGNED-BYTE 0x1401)
(def ^:const GL-COLOR-BUFFER-BIT 0x4000)
(def ^:const GL-TRIANGLES 0x0004)
(def ^:const GL-VERTEX-SHADER 0x8B31)
(def ^:const GL-FRAGMENT-SHADER 0x8B30)
(def ^:const GL-COMPILE-STATUS 0x8B81)
(def ^:const GL-LINK-STATUS 0x8B82)
(def ^:const GL-TEXTURE0 0x84C0)

;; GDK keyvals (gdkkeysyms.h) for keyboard->joypad.
(def ^:const GDK-KEY-UP 0xff52)
(def ^:const GDK-KEY-DOWN 0xff54)
(def ^:const GDK-KEY-LEFT 0xff51)
(def ^:const GDK-KEY-RIGHT 0xff53)
(def ^:const GDK-KEY-RETURN 0xff0d)
(def ^:const GDK-KEY-BACKSPACE 0xff08)
(def ^:const GDK-KEY-ESCAPE 0xff1b)

;; --- state ------------------------------------------------------------------
;; One window per process; the immutable record fields are the sink config, the
;; live GL/GTK handles live in this atom, read through (:key @ctx).
(defonce ctx (atom {:window nil :area nil :texture 0 :program 0 :vao 0
                    :w 0 :h 0 :quit false :render-id 0 :destroy-id 0
                    :key-press-id 0 :key-release-id 0 :aspect 1.0}))

(def gerror-t
  (ffi/layout [:struct [[:domain :uint] [:code :int] [:message :pointer]]]))

;; GdkEventKey (gdkevents.h): keyval is the 6th field, offset 28 on x86-64.
(def gdk-event-key-t
  (ffi/layout [:struct [[:type :int]
                        [:window :pointer]
                        [:send-event :int8]
                        [:time :uint]
                        [:state :uint]
                        [:keyval :uint]
                        [:length :int]
                        [:string :pointer]
                        [:hardware-keycode :uint16]
                        [:group :uint8]]]))

(defn g-error-msg [err]
  (let [p (ffi/read-field err gerror-t :message)]
    (when (and p (not (zero? p)))
      (ffi/ptr->string p))))

(defn parse-gl-version
  "(\"4.5 (Core Profile) Mesa ...\") -> [4 5]; missing parts default to 3."
  [s]
  (let [digits (->> (str/split (or s "") #"[ .]")
                    (keep #(re-matches #"\d+" %))
                    (take 2)
                    (map parse-long))]
    [(or (first digits) 3) (or (second digits) 3)]))

;; --- shaders ----------------------------------------------------------------
;; A full-screen quad generated from gl_VertexID, so no VBO/attributes and no
;; float marshalling. texcoord v=0 is the first uploaded row (top scanline).
(def vert-src
  (str/join "\n"
            ["#version 330 core"
             "out vec2 vTex;"
             "void main() {"
             "  vec2 pos[6] = vec2[6]("
             "    vec2(-1.0,  1.0), vec2( 1.0,  1.0), vec2( 1.0, -1.0),"
             "    vec2(-1.0,  1.0), vec2( 1.0, -1.0), vec2(-1.0, -1.0));"
             "  vec2 tex[6] = vec2[6]("
             "    vec2( 0.0,  0.0), vec2( 1.0,  0.0), vec2( 1.0,  1.0),"
             "    vec2( 0.0,  0.0), vec2( 1.0,  1.0), vec2( 0.0,  1.0));"
             "  gl_Position = vec4(pos[gl_VertexID], 0.0, 1.0);"
             "  vTex = tex[gl_VertexID];"
             "}"]))

(def frag-src
  (str/join "\n"
            ["#version 330 core"
             "in vec2 vTex;"
             "out vec4 FragColor;"
             "uniform sampler2D tex;"
             "void main() {"
             "  FragColor = texture(tex, vTex);"
             "}"]))

(defn shader-info-log [shader]
  (ffi/with-alloc [buf 1024]
    (gl-get-shader-info-log shader 1024 ffi/null buf)
    (ffi/ptr->string buf)))

(defn program-info-log [prog]
  (ffi/with-alloc [buf 1024]
    (gl-get-program-info-log prog 1024 ffi/null buf)
    (ffi/ptr->string buf)))

(defn compile-shader [type src]
  (let [shader (gl-create-shader type)]
    (ffi/with-c-string [src-ptr src]
      (ffi/with-alloc [pp (ffi/sizeof :pointer)]
        (ffi/write pp :pointer src-ptr)
        (gl-shader-source shader 1 pp ffi/null)))
    (gl-compile-shader shader)
    (ffi/with-out [ok :int]
      (gl-get-shaderiv shader GL-COMPILE-STATUS ok)
      (when (zero? (ffi/read ok :int))
        (run/log "[gl] shader compile failed:" (shader-info-log shader))
        (throw (ex-info "GLSL compile failed" {:type type}))))
    shader))

(defn link-program [vert frag]
  (let [vs (compile-shader GL-VERTEX-SHADER vert)
        fs (compile-shader GL-FRAGMENT-SHADER frag)
        prog (gl-create-program)]
    (gl-attach-shader prog vs)
    (gl-attach-shader prog fs)
    (gl-link-program prog)
    (ffi/with-out [ok :int]
      (gl-get-programiv prog GL-LINK-STATUS ok)
      (when (zero? (ffi/read ok :int))
        (run/log "[gl] program link failed:" (program-info-log prog))))
    (gl-delete-shader vs)
    (gl-delete-shader fs)
    prog))

(defn init-gl!
  "Compile/link the shader program, bind an empty VAO, point the sampler at
  texture unit 0. Requires the GL context to be current."
  []
  (let [prog (link-program vert-src frag-src)
        loc (gl-get-uniform-location prog "tex")]
    (gl-use-program prog)
    (gl-uniform-1i loc 0)
    (gl-active-texture GL-TEXTURE0)
    (ffi/with-out [vao :uint]
      (gl-gen-vertex-arrays 1 vao)
      (gl-bind-vertex-array (ffi/read vao :uint))
      (swap! ctx assoc :program prog :vao (ffi/read vao :uint)))))

;; --- GL drawing -------------------------------------------------------------
(defn init-texture! [w h]
  (when (zero? (:texture @ctx))
    (ffi/with-out [t :uint]
      (gl-gen-textures 1 t)
      (swap! ctx assoc :texture (ffi/read t :uint))))
  (gl-bind-texture GL-TEXTURE-2D (:texture @ctx))
  (gl-tex-parameteri GL-TEXTURE-2D GL-TEXTURE-MIN-FILTER GL-NEAREST)
  (gl-tex-parameteri GL-TEXTURE-2D GL-TEXTURE-MAG-FILTER GL-NEAREST)
  (gl-pixel-storei GL-UNPACK-ALIGNMENT 1))

(defn upload-frame! [{:keys [width height rgb]}]
  (init-texture! width height)
  (let [w width h height
        first? (or (not= (:w @ctx) w) (not= (:h @ctx) h))]
    (ffi/with-alloc [buf (count rgb)]
      (ffi/write-array buf rgb)
      (if first?
        (gl-tex-image-2d GL-TEXTURE-2D 0 GL-RGB8 w h 0 GL-RGB GL-UNSIGNED-BYTE buf)
        (gl-tex-sub-image-2d GL-TEXTURE-2D 0 0 0 w h GL-RGB GL-UNSIGNED-BYTE buf)))
    (swap! ctx assoc :w w :h h)))

;; --- viewport fitting -------------------------------------------------------
(defn pos-or
  "v if it is a positive number, else fallback (never throws)."
  [v fallback]
  (if (and (not (nil? v)) (pos? v)) v fallback))

(defn fit-viewport
  "Largest centered viewport of picture aspect ar inside an aw x ah window
  allocation. Returns [x y vw vh]; pillarboxes when the window is wider than
  the picture, letterboxes when taller. Nil when any arg is non-numeric or
  non-positive. number? guards first: pos? throws on nil, the exact crash class
  this guards against."
  [ar aw ah]
  (when (and (number? aw) (number? ah) (number? ar)
             (pos? aw) (pos? ah) (pos? ar))
    (let [win-ar (/ (double aw) (double ah))]
      (if (>= win-ar ar)
        (let [vh ah
              vw (max 1 (Math/round (* ah ar)))]
          [(quot (- aw vw) 2) 0 vw vh])
        (let [vw aw
              vh (max 1 (Math/round (/ aw ar)))]
          [0 (quot (- ah vh) 2) vw vh])))))

(defn draw-frame!
  "Draw the current texture as a full-screen quad into the viewport rect
  x y vw vh. Live sinks pass the fitted, centered rect (aspect preserved,
  black letterbox from the full-window clear); capture! passes 0 0 w h so
  readback stays pixel-exact."
  [x y vw vh]
  (when (and (pos? vw) (pos? vh))
    (gl-clear-color (float 0.0) (float 0.0) (float 0.0) (float 1.0))
    (gl-clear GL-COLOR-BUFFER-BIT)
    (gl-viewport x y vw vh)
    (gl-use-program (:program @ctx))
    (gl-bind-vertex-array (:vao @ctx))
    (gl-active-texture GL-TEXTURE0)
    (gl-bind-texture GL-TEXTURE-2D (:texture @ctx))
    (gl-draw-arrays GL-TRIANGLES 0 6)
    (gl-flush)))

;; glReadPixels answers rows bottom-to-top; PPM wants top-to-bottom.
(defn flip-rows [rgb w h]
  (let [row (* 3 w)
        out (byte-array (count rgb))]
    (dotimes [y h]
      (dotimes [x row]
        (aset out (+ (* y row) x)
              (aget rgb (+ (* (- h 1 y) row) x)))))
    out))

(defn capture!
  "Read the current GL framebuffer back as {:width :height :rgb} (or nil).
  Software cores draw the uploaded texture first; HW cores have already drawn
  into the back buffer during retro_run, so we read it directly."
  []
  (let [area (:area @ctx)]
    (when area
      (gtk-gl-area-make-current area)
      (let [hw? @run/hw-active
            w (if hw?
                (pos-or (gtk-widget-get-allocated-width area) (or (:disp-w @ctx) 1))
                (:w @ctx))
            h (if hw?
                (pos-or (gtk-widget-get-allocated-height area) (or (:disp-h @ctx) 1))
                (:h @ctx))]
        (when (and (pos? w) (pos? h))
          (when-not hw?
            (draw-frame! 0 0 w h))
          (gl-pixel-storei GL-PACK-ALIGNMENT 1)
          (gl-read-buffer GL-BACK)
          (let [n (* 3 w h)]
            (ffi/with-alloc [buf n]
              (gl-read-pixels 0 0 w h GL-RGB GL-UNSIGNED-BYTE buf)
              {:width w :height h :rgb (ffi/read-array buf :uint8 n)})))))))

;; --- signals ----------------------------------------------------------------
(defn render-cb [_area _user]
  ;; The frame is drawn in sink-present!; returning TRUE stops the default
  ;; clear so the just-drawn back buffer survives to the swap.
  true)

(def render-cb-ptr
  (ffi/foreign-callable render-cb [:pointer :pointer] :bool :collect-safe))

(defn destroy-cb [_widget _user]
  (swap! ctx assoc :quit true))

(def destroy-cb-ptr
  (ffi/foreign-callable destroy-cb [:pointer :pointer] :void :collect-safe))

;; --- keyboard ---------------------------------------------------------------
;; Same layout as libretro.tui: arrows=dpad, z/a=B, x/s=A, Enter=Start,
;; Backspace=Select, q/Escape=quit. keyval->joypad maps a GDK keyval to a
;; run/JOYPAD-* id; the callbacks conj/disj it from run/keys-down so a held
;; key stays held (GTK key-press repeats, which conj is idempotent against).
(def keyval->joypad
  {GDK-KEY-UP run/JOYPAD-UP
   GDK-KEY-DOWN run/JOYPAD-DOWN
   GDK-KEY-LEFT run/JOYPAD-LEFT
   GDK-KEY-RIGHT run/JOYPAD-RIGHT
   GDK-KEY-RETURN run/JOYPAD-START
   GDK-KEY-BACKSPACE run/JOYPAD-SELECT
   0x7a run/JOYPAD-B   ; z
   0x78 run/JOYPAD-A   ; x
   0x61 run/JOYPAD-B   ; a
   0x73 run/JOYPAD-A}) ; s

(defn key-press-cb [_widget event _user]
  (let [kv (ffi/read-field event gdk-event-key-t :keyval)]
    (cond
      (or (= kv 0x71) (= kv GDK-KEY-ESCAPE))
      (do (swap! ctx assoc :quit true) true)

      (contains? keyval->joypad kv)
      (do (swap! run/keys-down conj (get keyval->joypad kv)) true)

      :else false)))

(defn key-release-cb [_widget event _user]
  (let [kv (ffi/read-field event gdk-event-key-t :keyval)]
    (when (contains? keyval->joypad kv)
      (swap! run/keys-down disj (get keyval->joypad kv)))
    false))

(def key-press-cb-ptr
  (ffi/foreign-callable key-press-cb [:pointer :pointer :pointer] :bool :collect-safe))

(def key-release-cb-ptr
  (ffi/foreign-callable key-release-cb [:pointer :pointer :pointer] :bool :collect-safe))

;; --- HW render callbacks (SET_HW_RENDER) ------------------------------------
;; A HW core draws into our GL context during retro_run and signals the frame
;; boundary with RETRO_HW_FRAME_BUFFER_VALID through video_refresh. These are
;; the callbacks it gets inside the retro_hw_render_callback struct.
(defn hw-context-reset []
  ;; The core (re)acquires the context here; our job is to make it current so
  ;; its GL calls land in our GtkGLArea context.
  (when-let [area (:area @ctx)]
    (gtk-gl-area-make-current area))
  nil)

(def hw-context-reset-cb
  (ffi/foreign-callable hw-context-reset [] :void :collect-safe))

(defn hw-get-current-framebuffer []
  ;; Default (window-system) framebuffer: GtkGLArea renders to FBO 0.
  0)

(def hw-get-current-framebuffer-cb
  (ffi/foreign-callable hw-get-current-framebuffer [] :ulong :collect-safe))

(defn hw-get-proc-address [sym-ptr]
  ;; Resolve a GL symbol for the core via find-symbol (dlsym) on libGL.so.1.
  ;; That library exports the whole core GL 1.0-4.5 surface (verified: glClear,
  ;; glGenBuffers, glBindFramebuffer, ...), which is all a HW core asks for.
  ;; glXGetProcAddress is NOT used as a fallback: Mesa answers a non-NULL stub
  ;; for unknown names, which would hand the core a bogus pointer it cannot
  ;; tell from a real one.
  (let [sym (ffi/ptr->string sym-ptr)
        p (try (ffi/find-symbol @gl-lib sym) (catch Throwable _ nil))]
    (when-not p (run/log "[gl] get_proc_address miss:" sym))
    (or p 0)))

(def hw-get-proc-address-cb
  (ffi/foreign-callable hw-get-proc-address [:pointer] :pointer :collect-safe))

;; --- sink -------------------------------------------------------------------
(defn gl-start! []
  (reset! ctx {:window nil :area nil :texture 0 :program 0 :vao 0
               :w 0 :h 0 :quit false :render-id 0 :destroy-id 0
               :key-press-id 0 :key-release-id 0 :aspect 1.0})
  (gtk-init ffi/null ffi/null)
  (let [win (gtk-window-new GTK-WINDOW-TOPLEVEL)
        area (gtk-gl-area-new)]
    (gtk-window-set-default-size win 800 600)
    (gtk-window-set-title win "jolt-libretro")
    (gtk-gl-area-set-required-version area 3 2)
    (gtk-container-add win area)
    (let [rid (g-signal-connect-data area "render" render-cb-ptr ffi/null ffi/null 0)
          did (g-signal-connect-data win "destroy" destroy-cb-ptr ffi/null ffi/null 0)
          kp (g-signal-connect-data win "key-press-event" key-press-cb-ptr ffi/null ffi/null 0)
          kr (g-signal-connect-data win "key-release-event" key-release-cb-ptr ffi/null ffi/null 0)]
      (swap! ctx assoc :window win :area area :render-id rid :destroy-id did
             :key-press-id kp :key-release-id kr))
    (gtk-widget-show-all win)
    ;; Realize the window + GL area so the default framebuffer gets its real
    ;; allocation; without this pump the area stays 1x1 and only one pixel
    ;; renders. gtk_main_iteration_do(false) is non-blocking, so a fixed burst
    ;; is cheap and idempotent.
    (dotimes [_ 20]
      (gtk-main-iteration-do false))
    (gtk-gl-area-make-current area)
    (let [err (gtk-gl-area-get-error area)]
      (when (and err (not (zero? err)))
        (run/log "[gl] area error:" (g-error-msg err))))
    (let [ver (ffi/ptr->string (gl-get-string GL-VERSION))
          [maj min] (parse-gl-version ver)]
      (swap! ctx assoc :gl-major maj :gl-minor min)
      (run/log "[gl] " ver "|" (ffi/ptr->string (gl-get-string GL-RENDERER))))
    (init-gl!)
    (run/log "[gl] program" (:program @ctx) "vao" (:vao @ctx)
             "gl-error" (gl-get-error))
    (run/log "[gl] window + GL context ready")))

(defn pump-events! []
  (loop []
    (when (and (not (:quit @ctx)) (gtk-events-pending))
      (gtk-main-iteration-do false)
      (recur)))
  (not (:quit @ctx)))

(defn gl-stop! [readback]
  (when readback
    (when-let [{:keys [width height rgb]} (capture!)]
      (run/write-ppm {:width width :height height :rgb (flip-rows rgb width height)} readback)))
  (let [{:keys [window area render-id destroy-id key-press-id key-release-id]} @ctx]
    (when window
      (when (pos? render-id) (g-signal-handler-disconnect area render-id))
      (when (pos? destroy-id) (g-signal-handler-disconnect window destroy-id))
      (when (pos? key-press-id) (g-signal-handler-disconnect window key-press-id))
      (when (pos? key-release-id) (g-signal-handler-disconnect window key-release-id))
      (gtk-widget-destroy window)))
  (doseq [cb [render-cb-ptr destroy-cb-ptr key-press-cb-ptr key-release-cb-ptr
              hw-context-reset-cb hw-get-current-framebuffer-cb hw-get-proc-address-cb]]
    (ffi/free-callable cb))
  (reset! run/keys-down #{})
  (reset! run/hw-render-sink nil)
  (reset! run/hw-active false)
  (reset! ctx nil))

(defrecord GLWindowSink [readback frame-ms prev]
  run/VideoSink
  (run/sink-start! [this]
    (reset! run/hw-render-sink this)
    (gl-start!))
  (run/sink-hw-render! [_ cb]
    (let [ct (ffi/read-field cb core/hw-render-callback-t :context-type)]
      (if (contains? #{run/RETRO-HW-CONTEXT-OPENGL run/RETRO-HW-CONTEXT-OPENGL-CORE} ct)
        (do
          (ffi/write-field cb core/hw-render-callback-t :context-reset hw-context-reset-cb)
          (ffi/write-field cb core/hw-render-callback-t :get-current-framebuffer hw-get-current-framebuffer-cb)
          (ffi/write-field cb core/hw-render-callback-t :get-proc-address hw-get-proc-address-cb)
          ;; GtkGLArea defaults: depth buffer yes, stencil buffer no. (Enabling
          ;; stencil breaks color readback under Mesa llvmpipe, and modern HW
          ;; cores attach their own depth/stencil via FBOs anyway.)
          (ffi/write-field cb core/hw-render-callback-t :depth true)
          (ffi/write-field cb core/hw-render-callback-t :stencil false)
          (ffi/write-field cb core/hw-render-callback-t :bottom-left-origin true)
          (ffi/write-field cb core/hw-render-callback-t :version-major (or (:gl-major @ctx) 3))
          (ffi/write-field cb core/hw-render-callback-t :version-minor (or (:gl-minor @ctx) 3))
          (ffi/write-field cb core/hw-render-callback-t :cache-context true)
          (ffi/write-field cb core/hw-render-callback-t :context-destroy ffi/null)
          (ffi/write-field cb core/hw-render-callback-t :debug-context false)
          (run/log "[env] SET_HW_RENDER ctx" ct "GL" (:gl-major @ctx) "." (:gl-minor @ctx))
          true)
        (do
          (run/log "[env] SET_HW_RENDER unsupported context_type" ct)
          false))))
  (run/sink-frame-begin! [_]
    (when-let [area (:area @ctx)]
      (gtk-gl-area-make-current area)))
  (run/sink-present! [_ frame _i]
    (when frame
      (gtk-gl-area-make-current (:area @ctx))
      (upload-frame! frame)
      (let [area (:area @ctx)
            aw (pos-or (gtk-widget-get-allocated-width area)
                       (or (:disp-w @ctx) (:w @ctx)))
            ah (pos-or (gtk-widget-get-allocated-height area)
                       (or (:disp-h @ctx) (:h @ctx)))
            vp (or (fit-viewport (double (pos-or (:aspect @ctx) 1.0)) aw ah)
                   [0 0 aw ah])]
        ;; record what we fitted into, so tests/debug can assert the live path
        ;; without reading the (swap-timing-sensitive) GL back buffer
        (swap! ctx assoc :last-alloc [aw ah] :last-viewport vp)
        (let [[x y vw vh] vp]
          (draw-frame! x y vw vh)))
      (gtk-gl-area-queue-render (:area @ctx))))
  (run/sink-poll! [this]
    (let [now (System/nanoTime)
          target (+ @(:prev this) (* @(:frame-ms this) 1000000))
          wait-ms (quot (- target now) 1000000)]
      (when (pos? wait-ms) (Thread/sleep wait-ms))
      (reset! (:prev this) (if (pos? wait-ms) target now)))
    (pump-events!))
  (run/sink-stop! [this] (gl-stop! (:readback this))))

;; --- main -------------------------------------------------------------------
(defn -main [& args]
  (let [rom (first args)
        rest-args (vec (rest args))
        arg-after (fn [flag]
                    (let [i (.indexOf rest-args flag)]
                      (when (and (not (neg? i)) (< (inc i) (count rest-args)))
                        (nth rest-args (inc i)))))
        frames (try (some-> (first rest-args) parse-long) (catch Throwable _ nil))
        readback (arg-after "--readback")
        scale (or (some-> (arg-after "--scale") parse-long) 2)
        sink (->GLWindowSink readback (atom 16) (atom 0))]
    (when-not rom
      (run/log "usage: jolt play-gl -- <rom> [frames] [--readback path] [--scale N]")
      (System/exit 1))
    (if-not (run/setup! rom sink)
      (do (run/log "load failed")
          (System/exit 1))
      (try
        (let [av (run/read-av-info)
              fps (or (:fps av) 60.0)
              bw (:base-width av) bh (:base-height av)
              ar (let [a (some-> (:aspect-ratio av) double)]
                   (if (and a (pos? a)) a (/ (double bw) (max 1.0 (double bh)))))
              disp-w (max bw (* scale (Math/round (* bh ar))))
              disp-h (* scale bh)]
          (run/log "[av] fps" fps "geometry" bw "x" bh "aspect" ar "->" disp-w "x" disp-h)
          (swap! ctx assoc :aspect ar :disp-w disp-w :disp-h disp-h)
          (gtk-window-resize (:window @ctx) disp-w disp-h)
          (reset! (:frame-ms sink) (long (/ 1000.0 (max 1.0 (double fps)))))
          (run/run-frames! sink frames))
        (finally (run/teardown! sink))))
    (run/log "GL OK")))
