/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.hchen.slx.bodian

import com.hchen.superlyricx.plugin.api.CoreEngineFacade
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.CoreFetchResult
import com.hchen.superlyricx.plugin.api.LyricFormatHint
import com.hchen.superlyricx.plugin.api.PluginConfig
import com.hchen.superlyricx.plugin.api.PluginDexKitProvider
import com.hchen.superlyricx.plugin.api.PluginHttpClient
import com.hchen.superlyricx.plugin.api.PluginHttpRequest
import com.hchen.superlyricx.plugin.api.PluginHttpResponse
import com.hchen.superlyricx.plugin.api.PluginLogger
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.PluginLyricParser
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.ResolverPluginContext
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TimeoutPolicy
import com.hchen.superlyricx.plugin.api.TrackResolveContext
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.luckypray.dexkit.DexKitBridge
import java.io.ByteArrayInputStream
import java.io.InputStream

class BodianPluginTest {

    @Test
    fun lrcxParserDecodesWordTimingAndPairedTranslations() {
        // Octal 13 -> decimal 11 => c = 1, d = 1
        // relStart = (v1 + v2) / 2, relDur = (v1 - v2) / 2
        val raw = """
            [ti:夜曲]
            [ar:周杰伦]
            [al:十一月的萧邦]
            [kuwo:13]
            [00:10.00]<200,-200>一群<800,200>嗜血的
            [00:10.00]<0,0>A flock of bloodthirsty
            [00:15.50]<300,-300>蚂蚁
            [00:15.50]Ants
        """.trimIndent()

        assertTrue(BodianLrcxParser.canParse(raw))
        val doc = BodianLrcxParser.parse(raw, durationMs = 220_000L, lyricId = "kuwo:12345")
        assertNotNull(doc)
        doc!!

        assertEquals("夜曲", doc.title)
        assertEquals("周杰伦", doc.artist)
        assertEquals("十一月的萧邦", doc.album)
        assertEquals("kuwo:12345", doc.lyricId)
        assertEquals(2, doc.lines.size)

        val line0 = doc.lines[0]
        assertEquals(10_000L, line0.startMs)
        assertEquals("一群嗜血的", line0.text)
        assertEquals("A flock of bloodthirsty", line0.translation)
        assertEquals(2, line0.words.size)
        assertEquals("一群", line0.words[0].text)
        assertEquals(10_000L, line0.words[0].startMs)
        assertEquals(10_200L, line0.words[0].endMs)
        assertEquals("嗜血的", line0.words[1].text)
        assertEquals(10_500L, line0.words[1].startMs)
        assertEquals(10_800L, line0.words[1].endMs)

        val line1 = doc.lines[1]
        assertEquals(15_500L, line1.startMs)
        assertEquals("蚂蚁", line1.text)
        assertEquals("Ants", line1.translation)
    }

    @Test
    fun lrcxParserRejectsPlainLrcWithoutKuwoHeader() {
        val plainLrc = "[00:01.00]Hello world\n[00:04.00]Second line"
        assertFalse(BodianLrcxParser.canParse(plainLrc))
        assertNull(BodianLrcxParser.parse(plainLrc))
    }

    @Test
    fun rulesAssetParsingAndTitleNoiseCleaning() {
        val json = """
            {
              "targetPackage": "cn.wenyu.bodian",
              "anchorString": "LyricsRunner4Flutter",
              "maxLocalFileBytes": 1048576,
              "titleNoiseSuffixes": ["(Live)", " - Live"]
            }
        """.trimIndent()
        val rules = BodianRules.loadFromAsset(ByteArrayInputStream(json.toByteArray()))
        assertEquals(1_048_576L, rules.maxLocalFileBytes)
        assertEquals("晴天", rules.cleanTitle("晴天 (Live)"))
        assertEquals("稻香", rules.cleanTitle("稻香 - Live"))
        assertEquals("花海", rules.cleanTitle("花海"))
    }

    @Test
    fun resolverHoldsWhenHookEnabledAndCleansTitleWhenHookDisabled() {
        val config = FakePluginConfig()
        val resolver = BodianResolverPlugin()
        resolver.onLoad(FakeResolverContext(config))

        // Default: local hook enabled -> Hold(3000ms, FALLBACK_TO_CORE)
        val holdRes = resolver.resolve(
            FakeResolveContext(
                track = TrackSnapshot(packageName = "cn.wenyu.bodian", title = "七里香 (Live)", artist = "周杰伦"),
                config = config,
            ),
        )
        assertTrue(holdRes is ResolveResult.Hold)
        holdRes as ResolveResult.Hold
        assertEquals(3_000L, holdRes.timeoutMs)
        assertEquals(TimeoutPolicy.FALLBACK_TO_CORE, holdRes.timeoutPolicy)

        // Hook disabled -> Proceed with cleaned TrackOverride
        config.putBoolean(BodianSettings.KEY_ENABLE_LOCAL_HOOK, false)
        val proceedRes = resolver.resolve(
            FakeResolveContext(
                track = TrackSnapshot(packageName = "cn.wenyu.bodian", title = "七里香 (Live)", artist = "周杰伦"),
                config = config,
            ),
        )
        assertTrue(proceedRes is ResolveResult.Proceed)
        proceedRes as ResolveResult.Proceed
        assertEquals("七里香", proceedRes.overrideTrack?.title)

        // Hook disabled + blank title + pure_music policy -> ExplicitNoLyrics
        config.putString(BodianSettings.KEY_NO_LYRIC_BEHAVIOR, NoLyricBehavior.PURE_MUSIC.wireValue)
        config.putString(BodianSettings.KEY_PURE_MUSIC_PLACEHOLDER, "纯音乐演示")
        val pureRes = resolver.resolve(
            FakeResolveContext(
                track = TrackSnapshot(packageName = "cn.wenyu.bodian", title = ""),
                config = config,
            ),
        )
        assertTrue(pureRes is ResolveResult.ExplicitNoLyrics)
        assertEquals("纯音乐演示", (pureRes as ResolveResult.ExplicitNoLyrics).placeholderText)

        resolver.onUnload()
    }

    private class FakePluginConfig : PluginConfig {
        private val map = HashMap<String, Any>()
        override fun getBoolean(key: String, defaultValue: Boolean) = (map[key] as? Boolean) ?: defaultValue
        override fun getInt(key: String, defaultValue: Int) = (map[key] as? Int) ?: defaultValue
        override fun getLong(key: String, defaultValue: Long) = (map[key] as? Long) ?: defaultValue
        override fun getString(key: String, defaultValue: String) = (map[key] as? String) ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun putInt(key: String, value: Int) { map[key] = value }
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private object NoOpLogger : PluginLogger {
        override fun d(message: String) = Unit
        override fun i(message: String) = Unit
        override fun w(message: String, throwable: Throwable?) = Unit
        override fun e(message: String, throwable: Throwable?) = Unit
    }

    private object NoOpHttp : PluginHttpClient {
        override fun execute(request: PluginHttpRequest) = PluginHttpResponse(200, emptyMap(), ByteArray(0))
    }

    private object NoOpParser : PluginLyricParser {
        override fun parse(rawText: String, format: LyricFormatHint, title: String, artist: String, album: String, durationMs: Long, lyricId: String?) = null
        override fun parseBytes(rawBytes: ByteArray, format: LyricFormatHint, title: String, artist: String, album: String, durationMs: Long, lyricId: String?) = null
        override fun mergeTranslation(primary: PluginLyricDoc, translation: PluginLyricDoc) = primary
    }

    private object NoOpCore : CoreEngineFacade {
        override fun currentTrack(): TrackSnapshot? = null
        override fun fetchOnlineLyrics(query: CoreFetchQuery) = CoreFetchResult.NoLyrics
        override fun submitLyric(packageName: String, doc: PluginLyricDoc, options: SubmitOptions) = true
        override fun submitRawLyric(packageName: String, rawText: String, format: LyricFormatHint, meta: TrackSnapshot, options: SubmitOptions) = true
        override fun submitPureMusic(packageName: String, title: String, artist: String, durationMs: Long, placeholderText: String?) = true
        override fun submitOffset(packageName: String, offsetMs: Long) = Unit
        override fun withdrawLyric(packageName: String) = Unit
    }

    private object NoOpDexKit : PluginDexKitProvider {
        override fun isAvailable() = false
        override fun open(apkPath: String): DexKitBridge = error("unused in unit test")
        override fun cacheFor(packageName: String, versionCode: Long) = error("unused in unit test")
    }

    private class FakeResolverContext(
        override val config: PluginConfig,
    ) : ResolverPluginContext {
        override val pluginId = "com.hchen.slx.bodian"
        override val hostVersionCode = 100
        override val http = NoOpHttp
        override val parser = NoOpParser
        override val dexKit = NoOpDexKit
        override val logger = NoOpLogger
        override val core = NoOpCore
        override fun openAsset(path: String): InputStream? = null
    }

    private class FakeResolveContext(
        override val track: TrackSnapshot,
        override val config: PluginConfig,
    ) : TrackResolveContext {
        override val trackEpoch = 1L
        override val isCancelled = false
        override val core = NoOpCore
        override val http = NoOpHttp
        override val parser = NoOpParser
        override val logger = NoOpLogger
    }
}
