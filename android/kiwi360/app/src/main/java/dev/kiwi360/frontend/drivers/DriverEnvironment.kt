// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.drivers

import androidx.annotation.StringRes
import jp.xenia.emulator.R

/**
 * Environment variables set in the emulator's process before the Vulkan driver
 * loads (the kiwi_vulkan_driver_env cvar): Mesa drivers read their debug options
 * from them. Its text form, [toString], is the cvar's: NAME=VALUE pairs separated by ';'.
 */
data class DriverEnvironment(val variables: Map<String, String> = emptyMap()) {
    val isEmpty: Boolean get() = variables.isEmpty()

    fun has(option: DriverEnvOption): Boolean {
        return option.value in flags(variables[option.variable] ?: return false)
    }

    /** Turns an option on or off. A flag joins or leaves the others its variable holds. */
    fun toggle(option: DriverEnvOption): DriverEnvironment {
        val current = flags(variables[option.variable].orEmpty())
        val next = if (option.value in current) {
            current - option.value
        } else {
            current - option.excludes + option.value
        }
        return if (next.isEmpty()) without(option.variable) else with(option.variable, next.joinToString(","))
    }

    fun with(name: String, value: String) = DriverEnvironment(variables + (name to value))

    fun without(name: String) = DriverEnvironment(variables - name)

    /**
     * What is set beyond [options]: whole variables, or for the ones those options
     * are flags of, the flags they don't name.
     */
    fun others(options: List<DriverEnvOption>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((name, value) in variables) {
            val known = options.filter { it.variable == name }.map { it.value }.toSet()
            if (known.isEmpty()) {
                result[name] = value
            } else {
                val rest = flags(value) - known
                if (rest.isNotEmpty()) result[name] = rest.joinToString(",")
            }
        }
        return result
    }

    /** Drops what [others] lists for a variable, keeping the options set in it. */
    fun withoutOthers(name: String, options: List<DriverEnvOption>): DriverEnvironment {
        val kept = options.filter { it.variable == name && has(it) }.map { it.value }
        return if (kept.isEmpty()) without(name) else with(name, kept.joinToString(","))
    }

    override fun toString(): String = variables.entries.joinToString(";") { "${it.key}=${it.value}" }

    companion object {
        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        private fun flags(value: String): List<String> =
            value.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        fun parse(text: String): DriverEnvironment =
            DriverEnvironment(text.split(';').mapNotNull { parseVariable(it) }.toMap())

        /** A variable typed as NAME=VALUE, or null if it isn't one. */
        fun parseVariable(text: String): Pair<String, String>? {
            val equals = text.indexOf('=')
            if (equals <= 0) return null
            val name = text.substring(0, equals).trim()
            val value = text.substring(equals + 1).trim()
            // ';' separates variables in the cvar.
            if (!NAME.matches(name) || value.isEmpty() || ';' in value || value.any { it.isISOControl() }) return null
            return name to value
        }
    }
}

/**
 * A driver option offered by name: [value] is one of the comma-separated flags of
 * [variable].
 */
data class DriverEnvOption(
    val variable: String,
    val value: String,
    @StringRes val description: Int,
    /** Flags of the same variable that contradict this one. */
    val excludes: Set<String> = emptySet(),
)

/**
 * Turnip, the Mesa driver for Adreno: the flags of TU_DEBUG that change how it renders.
 * No other GPU has Mesa drivers the app can load.
 */
val TURNIP_OPTIONS = listOf(
    DriverEnvOption("TU_DEBUG", "sysmem", R.string.driver_env_tu_sysmem, excludes = setOf("gmem")),
    DriverEnvOption("TU_DEBUG", "gmem", R.string.driver_env_tu_gmem, excludes = setOf("sysmem")),
    DriverEnvOption("TU_DEBUG", "noubwc", R.string.driver_env_tu_noubwc),
    DriverEnvOption("TU_DEBUG", "nolrz", R.string.driver_env_tu_nolrz),
    DriverEnvOption("TU_DEBUG", "nobin", R.string.driver_env_tu_nobin),
    DriverEnvOption("TU_DEBUG", "flushall", R.string.driver_env_tu_flushall),
    DriverEnvOption("TU_DEBUG", "syncdraw", R.string.driver_env_tu_syncdraw),
)
