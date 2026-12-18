/*
 * tiny_angle_preload.c -- This file is part of tiny_container.
 *
 * Tiny Container is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published
 * by the Free Software Foundation, either version 3 of the License,
 * or any later version.
 *
 * Tiny Container is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see http://www.gnu.org/licenses/.
 */

/*
 * tiny_angle_preload.c – LD_PRELOAD shim that makes virgl_test_server
 * render through ANGLE (Vulkan backend) instead of the system GLES driver.
 *
 * Used by the "Mali GPU Acceleration" container option. Mali's OpenGL ES
 * driver misbehaves under virgl (texture uploads fail, only GL 2.1 is
 * exposed), while its Vulkan driver works, so ANGLE translates virgl's GLES
 * calls to Vulkan.
 *
 * virglrenderer's libepoxy loads "libEGL.so" / "libGLESv2.so" /
 * "libGLESv1_CM.so" by bare name. Shadowing those names with LD_LIBRARY_PATH
 * does not work: ANGLE needs libandroid.so, which pulls in system libraries
 * (libandroid_runtime.so) that must link against the real system libEGL.so.
 * So only those three dlopen() calls are redirected, to the ANGLE libraries
 * that sit next to this shim in the APK's native library directory. If ANGLE
 * cannot be loaded, the system library is used as before.
 */

#define _GNU_SOURCE
#include <android/log.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>

#define TAG "TinyAnglePreload"

static const struct {
    const char *from;
    const char *to;
} redirects[] = {
    {"libEGL.so", "libEGL_angle.so"},
    {"libGLESv2.so", "libGLESv2_angle.so"},
    {"libGLESv1_CM.so", "libGLESv1_CM_angle.so"},
};

typedef void *(*dlopen_fn)(const char *, int);

/* Directory this shim was loaded from (where the ANGLE libraries live). */
static int own_dir(char *buf, size_t size) {
    Dl_info info;
    if (!dladdr((void *)own_dir, &info) || !info.dli_fname) return -1;
    const char *slash = strrchr(info.dli_fname, '/');
    if (!slash) return -1;
    size_t len = (size_t)(slash - info.dli_fname);
    if (len >= size) return -1;
    memcpy(buf, info.dli_fname, len);
    buf[len] = '\0';
    return 0;
}

__attribute__((visibility("default")))
void *dlopen(const char *filename, int flags) {
    static dlopen_fn real_dlopen;
    if (!real_dlopen) real_dlopen = (dlopen_fn)dlsym(RTLD_NEXT, "dlopen");
    if (!real_dlopen) return NULL;

    if (filename) {
        for (size_t i = 0; i < sizeof(redirects) / sizeof(redirects[0]); i++) {
            if (strcmp(filename, redirects[i].from) != 0) continue;

            char dir[PATH_MAX];
            char path[PATH_MAX];
            if (own_dir(dir, sizeof(dir)) == 0 &&
                snprintf(path, sizeof(path), "%s/%s", dir, redirects[i].to) < (int)sizeof(path)) {
                void *handle = real_dlopen(path, flags);
                if (handle) return handle;
                fprintf(stderr, "%s: cannot load %s (%s), using system %s\n",
                        TAG, path, dlerror(), filename);
                __android_log_print(ANDROID_LOG_WARN, TAG, "cannot load %s, using system %s",
                                    path, filename);
            }
            break;
        }
    }
    return real_dlopen(filename, flags);
}
