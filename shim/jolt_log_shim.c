/* jolt-log-shim: variadic libretro log trampoline.
 * retro_log_printf_t is (enum level, const char *fmt, ...); jolt.ffi's
 * foreign-callable cannot read C varargs, so this shim formats them with
 * vsnprintf and forwards the finished string to a fixed-signature jolt
 * callback of the form (unsigned level, const char *msg).
 *
 * Built by install.sh: gcc -shared -fPIC -O2 -o shim/jolt_log_shim.so shim/jolt_log_shim.c
 */
#include <stdio.h>
#include <stdarg.h>

typedef void (*jolt_log_fn)(unsigned level, const char *msg);
static jolt_log_fn g_log = 0;

void jolt_log_set(jolt_log_fn f) { g_log = f; }

void jolt_log_cb(unsigned level, const char *fmt, ...) {
  if (!g_log) return;
  char buf[2048];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  g_log(level, buf);
}
