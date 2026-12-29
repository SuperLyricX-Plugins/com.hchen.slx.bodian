/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.hchen.slx.bodian

import com.hchen.superlyricx.plugin.api.LyricResolverPlugin
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.ResolverPluginContext
import com.hchen.superlyricx.plugin.api.TrackOverride
import com.hchen.superlyricx.plugin.api.TrackResolveContext
import com.hchen.superlyricx.plugin.api.TrackSnapshot

/**
 * Companion [LyricResolverPlugin] running inside SuperLyricX's isolated `:plugin` process.
 *
 * Coordinates cleanly with [BodianAppHookPlugin]:
 * - When local hook mode is enabled, immediately returns [ResolveResult.Hold] on every Bodian
 *   track switch so SuperLyricX's core online/audio pipeline waits for the in-app local cache
 *   hook without racing against it.
 * - When local hook mode is disabled in settings, cleans noisy suffixes (loaded from
 *   `assets/bodian-rules.json`) and returns [ResolveResult.Proceed] with a [TrackOverride],
 *   demonstrating organic metadata enhancement for SuperLyricX's built-in online fetcher.
 */
class BodianResolverPlugin : LyricResolverPlugin {

    @Volatile
    private var rules: BodianRules = BodianRules()

    @Volatile
    private var lastObservedTrackKey: String = ""

    override fun onLoad(context: ResolverPluginContext) {
        rules = BodianRules.loadFromAsset(context.openAsset(BodianRules.ASSET_PATH))
        context.logger.i(
            "BodianResolverPlugin loaded on SuperLyricX host v${context.hostVersionCode} " +
                "(noiseSuffixes=${rules.titleNoiseSuffixes.size})",
        )
    }

    override fun resolve(context: TrackResolveContext): ResolveResult {
        val track = context.track
        if (track.packageName != rules.targetPackage) {
            return ResolveResult.Proceed()
        }

        val behavior = BodianSettings.noLyricBehavior(context.config)
        if (BodianSettings.isLocalHookEnabled(context.config)) {
            val timeoutMs = BodianSettings.holdTimeoutMs(context.config)
            val policy = behavior.toTimeoutPolicy()
            context.logger.d(
                "Holding Bodian track \"${track.title}\" for ${timeoutMs}ms (policy=$policy) awaiting local cache hook",
            )
            return ResolveResult.Hold(
                timeoutMs = timeoutMs,
                timeoutPolicy = policy,
            )
        }

        // Local hook disabled by user: either mark blank tracks or clean title and delegate to core.
        if (track.title.isBlank() && behavior == NoLyricBehavior.PURE_MUSIC) {
            return ResolveResult.ExplicitNoLyrics(
                placeholderText = BodianSettings.pureMusicPlaceholder(context.config),
            )
        }

        val cleanedTitle = rules.cleanTitle(track.title)
        val overrideTrack = if (cleanedTitle != track.title && cleanedTitle.isNotBlank()) {
            context.logger.d("Cleaned Bodian title for core fallback: \"${track.title}\" -> \"$cleanedTitle\"")
            TrackOverride(title = cleanedTitle)
        } else {
            null
        }
        return ResolveResult.Proceed(overrideTrack = overrideTrack)
    }

    override fun onPlaybackStateChanged(snapshot: TrackSnapshot) {
        if (snapshot.packageName != rules.targetPackage) return
        val key = "${snapshot.title}|${snapshot.isPlaying}"
        if (key != lastObservedTrackKey) {
            lastObservedTrackKey = key
        }
    }

    override fun onUnload() {
        lastObservedTrackKey = ""
    }
}
