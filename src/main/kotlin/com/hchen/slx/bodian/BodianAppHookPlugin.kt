/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.hchen.slx.bodian

import com.hchen.hooktool.kt.argOrNull
import com.hchen.hooktool.kt.hook
import com.hchen.hooktool.reflect.Reflect
import com.hchen.superlyricx.plugin.api.AppHookContext
import com.hchen.superlyricx.plugin.api.AppHookPlugin
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.CoreFetchResult
import com.hchen.superlyricx.plugin.api.LyricFormatHint
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TrackOverride
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import java.io.File
import java.lang.reflect.Constructor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Official reference [AppHookPlugin] for Bodian Music (`cn.wenyu.bodian`).
 *
 * Hooks Bodian's `LyricsRunner4Flutter` constructor to capture the locally downloaded lyric file
 * path directly (bypassing truncated UI lyric models), parses Kuwo/Bodian LRCX word-by-word
 * lyrics (or standard LRC via `context.parser`), and submits them through `context.bridge`.
 *
 * Demonstrates:
 * - Static asset loading (`context.openAsset`)
 * - Lazy DexKit lookup with version-scoped cache (`context.dexKit.cacheFor` + `context.dexKit.open`)
 * - Unified HookTool 4.0 DSL (`hook(constructor) { after { ... } }` + `Reflect`)
 * - Full [com.hchen.superlyricx.plugin.api.AppPluginBridge] lifecycle (`holdTrack`, `submitLyric`,
 *   `submitRawLyric`, `submitPureMusic`, `submitOffset`, `releaseToCore`, `withdrawLyric`,
 *   `currentTrack`, `fetchOnlineLyrics`)
 */
class BodianAppHookPlugin : AppHookPlugin {

    private val installed = AtomicBoolean(false)
    private val eventSeq = AtomicLong(0L)
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SLX-BodianHook").apply { isDaemon = true }
    }

    @Volatile
    private var lastProcessedSignature: String? = null

    override fun onHookPackage(context: AppHookContext) {
        if (context.processName != context.packageName) {
            context.logger.d("Skipping auxiliary process ${context.processName}")
            return
        }
        if (!installed.compareAndSet(false, true)) {
            context.logger.d("BodianAppHookPlugin already installed in ${context.processName}")
            return
        }

        val rules = BodianRules.loadFromAsset(context.openAsset(BodianRules.ASSET_PATH))
        context.logger.i(
            "Initializing BodianAppHookPlugin on SuperLyricX host v${context.hostVersionCode} " +
                "(anchor=${rules.anchorString}, maxBytes=${rules.maxLocalFileBytes})",
        )

        val runnerClass = locateRunnerClass(context, rules)
        if (runnerClass == null) {
            context.bridge.setAutoHoldPolicy(context.packageName, enabled = false)
            context.logger.w("Could not locate ${rules.anchorString}; falling back to SuperLyricX core")
            return
        }

        val targetConstructor = findLyricRunnerConstructor(runnerClass)
        if (targetConstructor == null) {
            context.bridge.setAutoHoldPolicy(context.packageName, enabled = false)
            context.logger.w("No matching (Object, *, String) constructor on ${runnerClass.name}")
            return
        }

        // Sync dynamic auto-hold policy with user settings so SuperLyricX holds core online
        // search on track switch natively without needing a companion RESOLVER class.
        syncAutoHoldPolicy(context)

        targetConstructor.isAccessible = true
        hook(targetConstructor) {
            after {
                syncAutoHoldPolicy(context)
                if (!BodianSettings.isLocalHookEnabled(context.config)) {
                    return@after
                }
                val music = argOrNull<Any>(0)
                val filePath = argOrNull<String>(2)?.trim().orEmpty()
                val title = callStringMethod(music, "getName")
                val artist = callStringMethod(music, "getArtist")
                val album = callStringMethod(music, "getAlbum")
                val rid = getStringField(music, "rid")

                onLyricFileCaptured(
                    context = context,
                    rules = rules,
                    filePath = filePath,
                    title = title,
                    artist = artist,
                    album = album,
                    rid = rid,
                )
            }
        }

        context.logger.i("Hooked ${runnerClass.name} constructor (${targetConstructor.parameterTypes.size} args)")
    }

    private fun syncAutoHoldPolicy(context: AppHookContext) {
        val enabled = BodianSettings.isLocalHookEnabled(context.config)
        val timeoutMs = BodianSettings.holdTimeoutMs(context.config)
        val policy = BodianSettings.noLyricBehavior(context.config).toTimeoutPolicy()
        context.bridge.setAutoHoldPolicy(
            packageName = context.packageName,
            enabled = enabled,
            timeoutMs = timeoutMs,
            timeoutPolicy = policy,
        )
    }

    private fun locateRunnerClass(context: AppHookContext, rules: BodianRules): Class<*>? {
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            context.logger.w("ApplicationInfo.sourceDir is blank")
            return null
        }

        val apkFingerprint = computeApkVersionFingerprint(apkPath)
        val cache = context.dexKit.cacheFor(context.packageName, apkFingerprint)
        val cachedClassName = cache.getString(rules.dexCacheKey)
        if (!cachedClassName.isNullOrBlank()) {
            val loaded = runCatching { context.appClassLoader.loadClass(cachedClassName) }.getOrNull()
            if (loaded != null) {
                context.logger.d("DexKit cache hit: $cachedClassName (fp=$apkFingerprint)")
                return loaded
            }
            cache.remove(rules.dexCacheKey)
        }

        if (!context.dexKit.isAvailable()) {
            context.logger.w("DexKit native library unavailable in ${context.packageName}")
            return null
        }

        return runCatching {
            context.dexKit.open(apkPath).use { bridge ->
                val classes = bridge.findClass(
                    FindClass.create().matcher(
                        ClassMatcher.create().usingEqStrings(rules.anchorString),
                    ),
                )
                val chosen = classes.firstOrNull { !it.name.contains('$') } ?: classes.firstOrNull()
                if (chosen != null) {
                    cache.putString(rules.dexCacheKey, chosen.name)
                    context.logger.i("DexKit resolved ${rules.anchorString} -> ${chosen.name} (cached)")
                    context.appClassLoader.loadClass(chosen.name)
                } else {
                    null
                }
            }
        }.onFailure { err ->
            context.logger.e("DexKit lookup failed for ${rules.anchorString}", err)
        }.getOrNull()
    }

    /**
     * Selects the exact `(Music, *, String filePath)` constructor to avoid false matches on
     * synthetic or overloaded 3-arg constructors whose 3rd parameter is not a lyric path.
     */
    private fun findLyricRunnerConstructor(runnerClass: Class<*>): Constructor<*>? {
        for (constructor in runnerClass.declaredConstructors) {
            val paramTypes = constructor.parameterTypes
            if (paramTypes.size != 3) continue
            if (paramTypes[0].isPrimitive || paramTypes[0] == String::class.java) continue
            if (paramTypes[2] != String::class.java) continue
            return constructor
        }
        return null
    }

    private fun onLyricFileCaptured(
        context: AppHookContext,
        rules: BodianRules,
        filePath: String,
        title: String,
        artist: String,
        album: String,
        rid: String,
    ) {
        val signature = "$rid|$filePath|$title"
        if (filePath.isNotEmpty() && signature == lastProcessedSignature) {
            return
        }
        if (filePath.isNotEmpty()) {
            lastProcessedSignature = signature
        }

        val seq = eventSeq.incrementAndGet()
        val timeoutMs = BodianSettings.holdTimeoutMs(context.config)
        val noLyricBehavior = BodianSettings.noLyricBehavior(context.config)

        // Hold SuperLyricX core immediately so built-in online search waits while we parse locally.
        context.bridge.holdTrack(
            packageName = context.packageName,
            timeoutMs = timeoutMs,
            timeoutPolicy = noLyricBehavior.toTimeoutPolicy(),
        )

        worker.execute {
            if (eventSeq.get() != seq) return@execute
            processLyricEvent(
                context = context,
                rules = rules,
                seq = seq,
                filePath = filePath,
                title = title,
                artist = artist,
                album = album,
                rid = rid,
            )
        }
    }

    private fun processLyricEvent(
        context: AppHookContext,
        rules: BodianRules,
        seq: Long,
        filePath: String,
        title: String,
        artist: String,
        album: String,
        rid: String,
    ) {
        val currentTrack = context.bridge.currentTrack()
        val cleanOverride = buildTrackOverride(rules, title, artist, album)

        if (filePath.isEmpty()) {
            handleEmptyLyricPath(
                context = context,
                currentTrack = currentTrack,
                title = title,
                artist = artist,
                rid = rid,
                overrideTrack = cleanOverride,
            )
            return
        }

        val rawText = readLocalLyricText(context, filePath, rules.maxLocalFileBytes)
        if (rawText.isNullOrBlank()) {
            context.bridge.releaseToCore(context.packageName, cleanOverride)
            return
        }

        val effectiveTitle = title.ifBlank { currentTrack?.title.orEmpty() }
        val effectiveArtist = artist.ifBlank { currentTrack?.artist.orEmpty() }
        val effectiveAlbum = album.ifBlank { currentTrack?.album.orEmpty() }
        val effectiveDuration = currentTrack?.durationMs ?: 0L
        val lyricId = rid.takeIf { it.isNotBlank() }?.let { "kuwo:$it" }

        val manualOffsetMs = BodianSettings.manualOffsetMs(context.config)
        val enableCalibration = BodianSettings.enableCoreCalibration(context.config)
        val mergeTranslation = BodianSettings.mergeCoreTranslation(context.config)

        // 1. Kuwo/Bodian LRCX word-by-word format -> parse into structured PluginLyricDoc.
        // 2. Non-LRCX plain/LRC cache -> delegate to host's PluginLyricParser / submitRawLyric.
        var doc: PluginLyricDoc?
        val sourceLabel: String
        if (BodianLrcxParser.canParse(rawText)) {
            doc = BodianLrcxParser.parse(
                text = rawText,
                fallbackTitle = effectiveTitle,
                fallbackArtist = effectiveArtist,
                fallbackAlbum = effectiveAlbum,
                durationMs = effectiveDuration,
                lyricId = lyricId,
            )
            sourceLabel = "波点 LRCX 缓存"
        } else {
            if (!mergeTranslation) {
                val meta = (currentTrack ?: TrackSnapshot(packageName = context.packageName)).copy(
                    title = effectiveTitle,
                    artist = effectiveArtist,
                    album = effectiveAlbum,
                    durationMs = effectiveDuration,
                )
                val ok = context.bridge.submitRawLyric(
                    packageName = context.packageName,
                    rawText = rawText,
                    format = LyricFormatHint.AUTO,
                    meta = meta,
                    options = SubmitOptions(
                        offsetMs = manualOffsetMs,
                        enableCoreOffsetCalibration = enableCalibration,
                        sourceLabel = "波点 LRC 缓存",
                    ),
                )
                if (ok) {
                    context.logger.i("Submitted raw LRC cache via bridge.submitRawLyric (title=\"$effectiveTitle\")")
                    return
                }
            }
            doc = context.parser.parse(
                rawText = rawText,
                format = LyricFormatHint.AUTO,
                title = effectiveTitle,
                artist = effectiveArtist,
                album = effectiveAlbum,
                durationMs = effectiveDuration,
                lyricId = lyricId,
            )
            sourceLabel = "波点 LRC 缓存"
        }

        if (doc == null || doc.isEmpty) {
            context.logger.w("Failed to parse local lyric file: $filePath; releasing to core")
            context.bridge.releaseToCore(context.packageName, cleanOverride)
            return
        }

        // Optional: borrow SuperLyricX's built-in online fetcher to attach missing translations.
        val hasTranslation = doc.lines.any { !it.translation.isNullOrBlank() }
        if (mergeTranslation && !hasTranslation && effectiveTitle.isNotBlank()) {
            val coreResult = context.bridge.fetchOnlineLyrics(
                CoreFetchQuery(
                    title = rules.cleanTitle(effectiveTitle),
                    artist = effectiveArtist,
                    album = effectiveAlbum,
                    durationMs = effectiveDuration,
                ),
            )
            if (coreResult is CoreFetchResult.Success) {
                doc = context.parser.mergeTranslation(doc, coreResult.doc)
                context.logger.d("Merged translation from ${coreResult.providerName} into Bodian lyric")
            }
        }

        if (eventSeq.get() != seq) return

        val options = SubmitOptions(
            offsetMs = manualOffsetMs,
            enableCoreOffsetCalibration = enableCalibration,
            sourceLabel = sourceLabel,
        )
        submitWithEarlyTrackGuard(
            context = context,
            seq = seq,
            expectedTitle = effectiveTitle,
            doc = doc,
            options = options,
            manualOffsetMs = manualOffsetMs,
            attempt = 0,
        )
    }

    /**
     * Submits the parsed lyric document, handling the Bodian-specific timing window where
     * `LyricsRunner4Flutter` can be instantiated slightly before `MediaSession` updates
     * `system_server`'s active track snapshot.
     */
    private fun submitWithEarlyTrackGuard(
        context: AppHookContext,
        seq: Long,
        expectedTitle: String,
        doc: PluginLyricDoc,
        options: SubmitOptions,
        manualOffsetMs: Long,
        attempt: Int,
    ) {
        if (eventSeq.get() != seq) return
        val snap = context.bridge.currentTrack()
        val trackReady = snap != null &&
            snap.packageName == context.packageName &&
            (expectedTitle.isBlank() || snap.title.isBlank() || titlesRoughlyMatch(snap.title, expectedTitle))

        val submitted = context.bridge.submitLyric(context.packageName, doc, options)
        if (submitted) {
            if (manualOffsetMs != 0L) {
                context.bridge.submitOffset(context.packageName, manualOffsetMs)
            }
            context.logger.i(
                "Submitted Bodian cache lyric: title=\"${doc.title}\" lines=${doc.lines.size} " +
                    "words=${doc.lines.sumOf { it.words.size }} offset=${manualOffsetMs}ms",
            )
        }

        // If MediaSession hadn't switched to this track yet, schedule one short replay after
        // MediaSession settles so the track switch doesn't clear our early submission.
        if ((!submitted || !trackReady) && attempt < MAX_EARLY_REPLAY_ATTEMPTS) {
            worker.schedule(
                {
                    submitWithEarlyTrackGuard(
                        context = context,
                        seq = seq,
                        expectedTitle = expectedTitle,
                        doc = doc,
                        options = options,
                        manualOffsetMs = manualOffsetMs,
                        attempt = attempt + 1,
                    )
                },
                EARLY_REPLAY_DELAY_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun handleEmptyLyricPath(
        context: AppHookContext,
        currentTrack: TrackSnapshot?,
        title: String,
        artist: String,
        rid: String,
        overrideTrack: TrackOverride?,
    ) {
        // Guard against stale/preloaded empty-path verdicts for a different track.
        if (currentTrack != null && currentTrack.packageName == context.packageName) {
            val mediaId = currentTrack.mediaId.orEmpty()
            val idMismatch = rid.isNotBlank() && mediaId.isNotBlank() && !mediaId.contains(rid)
            val titleMismatch = title.isNotBlank() && currentTrack.title.isNotBlank() &&
                !titlesRoughlyMatch(title, currentTrack.title)
            if (idMismatch || titleMismatch) {
                context.logger.d(
                    "Ignoring mismatched empty-path verdict: rid=$rid title=\"$title\" vs current=\"${currentTrack.title}\"",
                )
                return
            }
        }

        when (BodianSettings.noLyricBehavior(context.config)) {
            NoLyricBehavior.FALLBACK_TO_CORE -> {
                context.logger.d("Bodian reported empty lyric path; releasing to SuperLyricX core")
                context.bridge.releaseToCore(context.packageName, overrideTrack)
            }

            NoLyricBehavior.PURE_MUSIC -> {
                val placeholder = BodianSettings.pureMusicPlaceholder(context.config)
                context.bridge.submitPureMusic(
                    packageName = context.packageName,
                    title = title.ifBlank { currentTrack?.title.orEmpty() },
                    artist = artist.ifBlank { currentTrack?.artist.orEmpty() },
                    durationMs = currentTrack?.durationMs ?: 0L,
                    placeholderText = placeholder,
                )
                context.logger.i("Bodian reported empty lyric path; submitted pure-music placeholder")
            }

            NoLyricBehavior.STAY_SILENT -> {
                context.bridge.withdrawLyric(context.packageName)
                context.logger.d("Bodian reported empty lyric path; withdrew lyric (STAY_SILENT)")
            }
        }
    }

    private fun readLocalLyricText(context: AppHookContext, filePath: String, maxBytes: Long): String? {
        val file = File(filePath)
        if (!file.isFile || !file.canRead()) {
            context.logger.w("Lyric cache file missing or unreadable: $filePath")
            return null
        }
        val length = file.length()
        if (length <= 0L || length > maxBytes) {
            context.logger.w("Lyric cache file size out of bounds ($length bytes): $filePath")
            return null
        }
        return runCatching { file.readText(Charsets.UTF_8) }
            .onFailure { err -> context.logger.w("Failed to read lyric cache file: $filePath", err) }
            .getOrNull()
    }

    private fun buildTrackOverride(
        rules: BodianRules,
        title: String,
        artist: String,
        album: String,
    ): TrackOverride? {
        val cleanedTitle = title.takeIf { it.isNotBlank() }?.let(rules::cleanTitle)
        val cleanedArtist = artist.takeIf { it.isNotBlank() }
        val cleanedAlbum = album.takeIf { it.isNotBlank() }
        if (cleanedTitle == null && cleanedArtist == null && cleanedAlbum == null) return null
        return TrackOverride(title = cleanedTitle, artist = cleanedArtist, album = cleanedAlbum)
    }

    private fun computeApkVersionFingerprint(apkPath: String): Long {
        val apkFile = File(apkPath)
        val pathHash = apkPath.hashCode().toLong() and 0xFFFFFFFFL
        val sizePart = (apkFile.length() and 0xFFFFL) shl 32
        val mtimePart = (apkFile.lastModified() / 1_000L) and 0xFFFFL
        return pathHash xor sizePart xor (mtimePart shl 48)
    }

    private fun titlesRoughlyMatch(a: String, b: String): Boolean {
        val na = a.trim().lowercase()
        val nb = b.trim().lowercase()
        if (na == nb) return true
        return na.contains(nb) || nb.contains(na)
    }

    private fun callStringMethod(target: Any?, methodName: String): String {
        if (target == null) return ""
        return runCatching {
            val method = Reflect.findMethodExactIfExists(target.javaClass, methodName) ?: return ""
            (Reflect.callMethod(method, target) as? String)?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun getStringField(target: Any?, fieldName: String): String {
        if (target == null) return ""
        return runCatching {
            (Reflect.getObjectFieldIfExists(target, fieldName) as? String)?.trim().orEmpty()
        }.getOrDefault("")
    }

    companion object {
        private const val EARLY_REPLAY_DELAY_MS = 450L
        private const val MAX_EARLY_REPLAY_ATTEMPTS = 2
    }
}
