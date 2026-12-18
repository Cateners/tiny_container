// MaliGpuOptions.kt -- This file is part of tiny_container.
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4.ui.misc

import android.content.Context
import com.fct.tc4.R

/**
 * Adds a "Mali GPU Acceleration" option group to a container's options.
 *
 * Container configs come from the container image, and the published images only carry
 * Virgl and Adreno options, so the group is added to every container the first time it is
 * opened. It goes right after the existing Virgl option (inside the "Graphics Acceleration"
 * group), or at the end of the option list if there is none.
 *
 * Both options run virgl_test_server on the Android side and point the container's Mesa
 * at it (GALLIUM_DRIVER=virpipe), reporting OpenGL 4.1 instead of virgl's default 2.1:
 *  - ANGLE: virgl renders through ANGLE on the Vulkan driver (libtiny_angle_preload.so
 *    redirects virgl's EGL/GLES loading to ANGLE). Works on Mali drivers whose OpenGL ES
 *    path is broken under virgl.
 *  - System GLES: virgl renders through the Mali OpenGL ES driver directly. Faster on some
 *    devices, broken on others.
 */
object MaliGpuOptions {

    /** Set at the config root once the group has been added, so deleting it is respected. */
    private const val ADDED_KEY = "mali_gpu_options_added"

    private const val VIRGL_SERVER =
        "\$BIN_DIR/virgl_test_server --use-egl-surfaceless --use-gles --socket-path=\$CACHE_DIR/tmp/.virgl_test &"
    private const val ANGLE_PRELOAD = "LD_PRELOAD=\$CACHE_DIR/applib/libtiny_angle_preload.so"
    private const val STOP_SERVER = "pkill -f virgl_test_server"
    private val GUEST_ENV = listOf(
        "GALLIUM_DRIVER=virpipe",
        "MESA_GL_VERSION_OVERRIDE=4.1COMPAT",
        "MESA_GLSL_VERSION_OVERRIDE=410",
    )

    /**
     * Adds the group to [config] unless it was added before.
     * @return true if [config] was changed and should be saved.
     */
    @Suppress("UNCHECKED_CAST")
    fun addIfMissing(context: Context, config: MutableMap<String, Any>): Boolean {
        if (config[ADDED_KEY] == true) return false

        val options = config["options"] as? MutableList<Any>
            ?: mutableListOf<Any>().also { config["options"] = it }
        // The container image may already ship such an option.
        if (findOption(options, "libtiny_angle_preload") == null) {
            val group = buildGroup(context)
            val virgl = findOption(options, "virgl_test_server")
            if (virgl != null) {
                virgl.first.add(virgl.second + 1, group)
            } else {
                options.add(group)
            }
        }
        config[ADDED_KEY] = true
        return true
    }

    private fun buildGroup(context: Context): MutableMap<String, Any> = linkedMapOf(
        "type" to "options",
        "name" to context.getString(R.string.tc4_mali_gpu_group_name),
        "description" to context.getString(R.string.tc4_mali_gpu_group_desc),
        "options" to mutableListOf<Any>(
            option(
                name = context.getString(R.string.tc4_mali_gpu_angle_name),
                description = context.getString(R.string.tc4_mali_gpu_angle_desc),
                preStart = "$ANGLE_PRELOAD $VIRGL_SERVER",
            ),
            option(
                name = context.getString(R.string.tc4_mali_gpu_gles_name),
                description = context.getString(R.string.tc4_mali_gpu_gles_desc),
                preStart = VIRGL_SERVER,
            ),
        ),
    )

    private fun option(name: String, description: String, preStart: String): MutableMap<String, Any> =
        linkedMapOf(
            "type" to "option",
            "name" to name,
            "description" to description,
            "env" to GUEST_ENV.toMutableList(),
            "pre_start_host_command" to preStart,
            "post_end_host_command" to STOP_SERVER,
            "enabled" to false,
        )

    /**
     * Finds the first option whose pre-start host command contains [command], searching
     * nested groups too. Returns the list holding it and its index in that list.
     */
    @Suppress("UNCHECKED_CAST")
    private fun findOption(options: MutableList<Any>, command: String): Pair<MutableList<Any>, Int>? {
        for ((index, node) in options.withIndex()) {
            val map = node as? Map<String, Any> ?: continue
            when (map["type"]) {
                "option" -> {
                    val preStart = map["pre_start_host_command"] as? String ?: continue
                    if (command in preStart) return options to index
                }
                "options" -> {
                    val children = map["options"] as? MutableList<Any> ?: continue
                    findOption(children, command)?.let { return it }
                }
            }
        }
        return null
    }
}
