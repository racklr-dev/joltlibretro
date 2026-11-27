# Video sinks

Status: steps 1-2 done - VideoSink protocol + PPMSink/TUISink refactor (run.clj,
tui.clj); GL-window sink (gl.clj: Gtk3+GtkGLArea + GLSL shaders) proven
byte-for-byte against the PPM sink on gambatte (160x144) and quicknes
(240x224), with keyboard input and aspect-corrected, letterboxed scaling.
Step 3 half done - the SET_HW_RENDER arm is wired and regression-tested
(retro_hw_render_callback struct + context_reset/get_current_framebuffer/
get_proc_address callbacks + RETRO_HW_FRAME_BUFFER_VALID swap + hw-active
flag + GET_PREFERRED_HW_RENDER); a hardware core (Flycast) proving the GL
context precedes load is still pending.

## The funnel

`libretro.run/video-refresh` is the single place a core's pixels enter Jolt.
It decodes whatever `RETRO_ENVIRONMENT_SET_PIXEL_FORMAT` announced into the
`run/framebuffer` atom - `{:width :height :rgb}`, flat RGB bytes. That atom is
already the seam: `run-frames!` hands each frame to a `sink` fn today.

Two families of sink sit on either side of that seam:

1. **Framebuffer sinks** - consume the decoded RGB.
   - PPM headless (`run/write-ppm`, `run.clj`)
   - ANSI terminal TUI (`libretro.tui`)
   - later: GIF recorder, VNC, kitty graphics
   These work for every core.

2. **GL-context sinks** - own the GL context the core renders into.
   - GL window (Gtk3 + GtkGLArea, this doc)
   - headless FBO (recording hardware cores without a window)
   Software cores still go through the funnel (decode -> texture upload -> draw);
   **hardware cores** (Flycast, Beetle-PSX-HW, Mupen64Plus-Next, parallel-n64,
   PPSSPP) call GL themselves inside `retro_run`, so the context must exist
   *before* `retro_load_game`. The GL sink is what unlocks those cores.

## VideoSink protocol

```clojure
(defprotocol VideoSink
  (sink-start! [sink]   "Acquire the display before retro_load_game; nil or throw.")
  (sink-present! [sink frame i] "Show frame i. frame is decoded RGB for software cores; nil for HW cores (they already drew).")
  (sink-poll! [sink]    "Pump input/events for live sinks; truthy = keep running.")
  (sink-stop! [sink]    "Release the display after retro_unload_game.")
  (sink-hw-render! [sink cb] "Fill the retro_hw_render_callback layout for SET_HW_RENDER; truthy = supported.")
  (sink-frame-begin! [sink] "Make the GL context current before each retro_run; no-op for software sinks."))
```

`run/setup!` changes from `[rom]` to `[rom sink]`: it calls `(sink-start! sink)`
first, then registers callbacks + init + load-game. `run/run-frames!` becomes
sink-driven:

```clojure
(defn run-frames! [sink n]
  (if n
    (dotimes [i n] (core-call :run) (sink-present! sink @framebuffer i))
    (loop [i 0]
      (when (sink-poll! sink)
        (core-call :run)
        (sink-present! sink @framebuffer i)
        (recur (inc i))))))
```

PPM and the TUI become sink records; the TUI's tight pacing loop moves into its
`sink-poll!` / `sink-present!`.

## Hardware-core path

A hardware core asks for GL through `RETRO_ENVIRONMENT_SET_HW_RENDER` (14).
Data is a pointer to a `retro_hw_render_callback` the frontend fills in:

```clojure
(def hw-render-cb-t
  (ffi/layout [:struct
               [[:context-type :int]                ; 0 (enum, 4 bytes)
                [:context-reset :pointer]            ; 8
                [:get-current-framebuffer :pointer]  ; 16
                [:get-proc-address :pointer]         ; 24
                [:depth :bool]                       ; 32
                [:stencil :bool]                     ; 33
                [:bottom-left-origin :bool]          ; 34
                [:version-major :uint]               ; 36
                [:version-minor :uint]               ; 40
                [:cache-context :bool]               ; 44
                [:context-destroy :pointer]          ; 48
                [:debug-context :bool]]]))           ; 56, sizeof 64
```

Callback slots (all `foreign-callable`, `:collect-safe`):

- `context_reset` - `[] :void`; makes the GL context current. `context_destroy`
  is left NULL: this frontend never destroys the context while a game is
  loaded, so the core frees its GL resources in `retro_unload_game`.
- `get_current_framebuffer` - `[] :ulong`; the FBO id to render into, 0 =
  default framebuffer.
- `get_proc_address` - `[:pointer] :pointer`; resolves the GL symbol via
  `find-symbol` (dlsym) on libGL.so.1. NOT glXGetProcAddress: Mesa answers a
  non-NULL stub for unknown names, which would hand the core a bogus pointer
  it cannot tell from a real one.

Context type enum (correct values): NONE=0, OPENGL=1, OPENGLES2=2,
OPENGL_CORE=3, OPENGLES3=4, OPENGLES_VERSION=5, VULKAN=6.

`run/environment` has the SET_HW_RENDER arm: the active sink reads the
context_type the core wants (OPENGL=1 and OPENGL_CORE=3 are accepted), fills
the callback struct, and answers true; an unsupported type (Vulkan etc.) or a
software sink answers false. `run/hw-active` records the answer.
`GET_PREFERRED_HW_RENDER` (56) answers OPENGL_CORE when a GL sink is active.

For HW cores `video-refresh` receives `RETRO_HW_FRAME_BUFFER_VALID` ((void*)-1)
to signal the swap - jolt delivers it as the unsigned 64-bit address 2^64-1,
never -1 - and NULL for a duplicated frame; there is no decoded framebuffer.
`run-frames!` calls `sink-frame-begin!` before each `retro_run` so the GL sink
makes its context current; `sink-present!` with a nil frame just
queue-renders the swap.

The load order matters: `sink-start!` must create the window and realize the
GL context *before* `retro_load_game`, because the core calls `context_reset`
during load.

## GL-window sink (implemented, step 2)

Window toolkit: **Gtk3 + GtkGLArea** over the SYSTEM libs (`libgtk-3.so.0`,
`libGL.so.1`). The nix-store GTK3 is NOT loadable here: its glib-2.88.3 needs
GLIBC_2.43 while this host's system glibc is 2.41, so the dlopen fails. System
Debian GTK3 (3.24.49) + Mesa libglvnd load cleanly and need no :jolt/native.

GDK on this host refuses GL context versions < 3.2 and only creates CORE
profiles, so the first slice already uses GLSL shaders rather than immediate
mode: the quad is generated from `gl_VertexID` in the vertex shader, so there
is no VBO and no attribute plumbing; an empty VAO is bound because core
profile requires one. GLSL `#version 330 core` + `texture()`.

FFI mechanics - same pattern as `cores.clj` (`load-library` + `find-symbol` +
`pointer-fn`, not `defcfn`, because these libs are dlopen'd, not linked):

- `libgtk-3.so.0`: gtk_init, gtk_window_new, gtk_window_set_default_size,
  gtk_window_resize, gtk_gl_area_new, gtk_gl_area_set_required_version,
  gtk_container_add, gtk_widget_show_all, g_signal_connect_data,
  g_signal_handler_disconnect, gtk_gl_area_make_current,
  gtk_gl_area_queue_render, gtk_gl_area_get_error, gtk_events_pending,
  gtk_main_iteration_do, gtk_widget_destroy.
- `libGL.so.1` (libglvnd): texture + shader + readback entry points
  (glGenTextures ... glReadPixels, glCreateShader ... glDrawArrays).

We do **not** call `gtk_main`; we drive `gtk_main_iteration_do` from
`sink-poll!`, keeping the tight pacing loop Jolt-side (like the TUI).

Software-core frame path in `sink-present!`:
1. `gtk_gl_area_make_current`
2. `glTexImage2D` (first frame, `GL_RGB8`) / `glTexSubImage2D` (after) upload
   of the decoded `frame.rgb`
3. `glUseProgram` + `glBindVertexArray` + `glDrawArrays(GL_TRIANGLES, 0, 6)`;
   `glFlush`; `gtk_gl_area_queue_render`.

Three gotchas that each cost real debugging time:
- **Pump events after `gtk_widget_show_all`** (a burst of non-blocking
  `gtk_main_iteration_do`) or the GL area never realizes and the default
  framebuffer stays 1x1 - only one pixel renders.
- **`glReadBuffer(GL_BACK)` before `glReadPixels`** in capture! - GtkGLArea
  leaves the read buffer on front, so the default readback is black.
- **glReadPixels is bottom-to-top**, so the PPM writer flips rows
  (`flip-rows`); the live window is already right-side-up because the draw
  puts image top at GL top.

### Aspect + scaling (done)

The window is sized to the core's *display* aspect, not the raw framebuffer:
gambatte reports 160:144 (square), quicknes 4:3, so quicknes opens at 299x224
(its 240x224 crop stretched to 4:3) instead of 240x224. `--scale N` multiplies
both dimensions (default 2). On resize/maximize the image stays aspect-correct:
`fit-viewport` computes the largest centered rect of the picture's aspect inside
the window allocation, clears the whole framebuffer black, and draws the quad
into that rect (pillarbox/letterbox). Capture reads the native texture size, so
`--readback` stays byte-identical to the PPM sink regardless of window size.

### Keyboard (done)

The window connects `key-press-event`/`key-release-event` and maps GDK keyvals
into `run/keys-down`, exactly like libretro.tui: arrows = dpad, z/a = B,
x/s = A, Enter = Start, Backspace = Select, q/Escape = quit. The GdkEventKey
struct is read with a `ffi/layout` (keyval at offset 28 on x86-64).

## Recording hardware cores

`GET_CURRENT_SOFTWARE_FRAMEBUFFER` (55): the frontend passes
`{:data :width :height :pitch :format}` and the core renders the current frame
into that buffer in software. Slow path, for screenshots/recording only -
not per-frame.

## Next steps

1. DONE - `VideoSink` protocol + refactor run.clj (PPM + TUI become sinks;
   smoke/play/play-tui all green).
2. DONE - Gtk3+GtkGLArea window: software texture path (readback byte-identical
   to the PPM sink on both cores), keyboard input, aspect-corrected letterbox
   scaling.
3. DONE - SET_HW_RENDER arm: retro_hw_render_callback struct + callbacks +
   GET_PREFERRED_HW_RENDER + RETRO_HW_FRAME_BUFFER_VALID swap, regression-
   tested (hw-cb offsets, parse-gl-version, get_proc_address, env accept/
   decline). Next: fetch the Flycast core and prove the GL context precedes
   load end-to-end.
