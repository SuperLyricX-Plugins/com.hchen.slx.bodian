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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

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
    fun settingsClampingAndTimeoutPolicyMapping() {
        val config = FakePluginConfig()
        assertTrue(BodianSettings.isLocalHookEnabled(config))
        assertEquals(3_000L, BodianSettings.holdTimeoutMs(config))
        assertEquals(TimeoutPolicy.FALLBACK_TO_CORE, BodianSettings.noLyricBehavior(config).toTimeoutPolicy())

        config.putBoolean(BodianSettings.KEY_ENABLE_LOCAL_HOOK, false)
        config.putInt(BodianSettings.KEY_HOOK_HOLD_TIMEOUT_MS, 999_999)
        config.putString(BodianSettings.KEY_NO_LYRIC_BEHAVIOR, NoLyricBehavior.STAY_SILENT.wireValue)
        config.putInt(BodianSettings.KEY_MANUAL_OFFSET_MS, -99_999)

        assertFalse(BodianSettings.isLocalHookEnabled(config))
        assertEquals(10_000L, BodianSettings.holdTimeoutMs(config))
        assertEquals(TimeoutPolicy.STAY_SILENT, BodianSettings.noLyricBehavior(config).toTimeoutPolicy())
        assertEquals(-5_000L, BodianSettings.manualOffsetMs(config))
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
}
