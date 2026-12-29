/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.hchen.slx.bodian

import com.hchen.superlyricx.plugin.api.PluginConfig
import com.hchen.superlyricx.plugin.api.TimeoutPolicy
import org.json.JSONObject
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Policy applied when Bodian reports an empty lyric file path or when the hook hold times out.
 */
enum class NoLyricBehavior(val wireValue: String) {
    FALLBACK_TO_CORE("fallback_to_core"),
    PURE_MUSIC("pure_music"),
    STAY_SILENT("stay_silent");

    fun toTimeoutPolicy(): TimeoutPolicy = when (this) {
        FALLBACK_TO_CORE -> TimeoutPolicy.FALLBACK_TO_CORE
        PURE_MUSIC, STAY_SILENT -> TimeoutPolicy.STAY_SILENT
    }

    companion object {
        fun fromWire(raw: String?): NoLyricBehavior =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) }
                ?: FALLBACK_TO_CORE
    }
}

/**
 * Static plugin rules bundled under `assets/bodian-rules.json`, loaded via `context.openAsset(...)`.
 */
data class BodianRules(
    val targetPackage: String = DEFAULT_TARGET_PACKAGE,
    val anchorString: String = DEFAULT_ANCHOR_STRING,
    val dexCacheKey: String = DEFAULT_DEX_CACHE_KEY,
    val maxLocalFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    val titleNoiseSuffixes: List<String> = DEFAULT_NOISE_SUFFIXES,
) {
    /**
     * Strips known noisy suffixes (e.g. `(Live)`) when delegating to SuperLyricX core online lookup.
     */
    fun cleanTitle(rawTitle: String): String {
        var cleaned = rawTitle.trim()
        for (suffix in titleNoiseSuffixes) {
            if (suffix.isNotEmpty() && cleaned.endsWith(suffix, ignoreCase = true)) {
                cleaned = cleaned.dropLast(suffix.length).trimEnd()
            }
        }
        return cleaned.ifEmpty { rawTitle.trim() }
    }

    companion object {
        const val ASSET_PATH = "bodian-rules.json"
        const val DEFAULT_TARGET_PACKAGE = "cn.wenyu.bodian"
        const val DEFAULT_ANCHOR_STRING = "LyricsRunner4Flutter"
        const val DEFAULT_DEX_CACHE_KEY = "bodian_lyrics_runner_class_v1"
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L
        val DEFAULT_NOISE_SUFFIXES = listOf("(Live)", "（Live）", "[Live]", " - Live")

        fun loadFromAsset(stream: InputStream?): BodianRules {
            if (stream == null) return BodianRules()
            return runCatching {
                val raw = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                val obj = JSONObject(raw)
                val suffixesArr = obj.optJSONArray("titleNoiseSuffixes")
                val suffixes = if (suffixesArr != null && suffixesArr.length() > 0) {
                    buildList(suffixesArr.length()) {
                        for (i in 0 until suffixesArr.length()) {
                            val item = suffixesArr.optString(i, "").trim()
                            if (item.isNotEmpty()) add(item)
                        }
                    }
                } else {
                    DEFAULT_NOISE_SUFFIXES
                }
                BodianRules(
                    targetPackage = obj.optString("targetPackage", DEFAULT_TARGET_PACKAGE).ifBlank { DEFAULT_TARGET_PACKAGE },
                    anchorString = obj.optString("anchorString", DEFAULT_ANCHOR_STRING).ifBlank { DEFAULT_ANCHOR_STRING },
                    dexCacheKey = obj.optString("dexCacheKey", DEFAULT_DEX_CACHE_KEY).ifBlank { DEFAULT_DEX_CACHE_KEY },
                    maxLocalFileBytes = obj.optLong("maxLocalFileBytes", DEFAULT_MAX_FILE_BYTES)
                        .coerceIn(64L * 1024L, 8L * 1024L * 1024L),
                    titleNoiseSuffixes = suffixes,
                )
            }.getOrDefault(BodianRules())
        }
    }
}

/**
 * Strongly-typed wrapper over [PluginConfig] matching every entry in `slxp-plugin-manifest.json`'s
 * `settingsSchema` (`BOOLEAN`, `INT`, `SELECT`, `STRING`).
 */
object BodianSettings {
    const val KEY_ENABLE_LOCAL_HOOK = "enable_local_hook"
    const val KEY_HOOK_HOLD_TIMEOUT_MS = "hook_hold_timeout_ms"
    const val KEY_NO_LYRIC_BEHAVIOR = "no_lyric_behavior"
    const val KEY_MERGE_CORE_TRANSLATION = "merge_core_translation"
    const val KEY_ENABLE_CORE_CALIBRATION = "enable_core_calibration"
    const val KEY_MANUAL_OFFSET_MS = "manual_offset_ms"
    const val KEY_PURE_MUSIC_PLACEHOLDER = "pure_music_placeholder"

    const val DEFAULT_HOLD_TIMEOUT_MS = 3_000
    const val DEFAULT_PURE_MUSIC_PLACEHOLDER = "纯音乐，请欣赏"

    fun isLocalHookEnabled(config: PluginConfig): Boolean =
        config.getBoolean(KEY_ENABLE_LOCAL_HOOK, true)

    fun holdTimeoutMs(config: PluginConfig): Long =
        config.getInt(KEY_HOOK_HOLD_TIMEOUT_MS, DEFAULT_HOLD_TIMEOUT_MS)
            .coerceIn(500, 10_000)
            .toLong()

    fun noLyricBehavior(config: PluginConfig): NoLyricBehavior =
        NoLyricBehavior.fromWire(config.getString(KEY_NO_LYRIC_BEHAVIOR, NoLyricBehavior.FALLBACK_TO_CORE.wireValue))

    fun mergeCoreTranslation(config: PluginConfig): Boolean =
        config.getBoolean(KEY_MERGE_CORE_TRANSLATION, false)

    fun enableCoreCalibration(config: PluginConfig): Boolean =
        config.getBoolean(KEY_ENABLE_CORE_CALIBRATION, false)

    fun manualOffsetMs(config: PluginConfig): Long =
        config.getInt(KEY_MANUAL_OFFSET_MS, 0).coerceIn(-5_000, 5_000).toLong()

    fun pureMusicPlaceholder(config: PluginConfig): String =
        config.getString(KEY_PURE_MUSIC_PLACEHOLDER, DEFAULT_PURE_MUSIC_PLACEHOLDER)
            .trim()
            .ifEmpty { DEFAULT_PURE_MUSIC_PLACEHOLDER }
}
