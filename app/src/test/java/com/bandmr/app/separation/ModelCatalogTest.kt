package com.bandmr.app.separation

import com.bandmr.app.data.Stem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun `경량과 구 id는 6스템 균형형으로 읽는다`() {
        assertEquals(Tier.S6_BALANCED, Tier.fromId(null))
        assertEquals(Tier.S6_BALANCED, Tier.fromId(""))
        assertEquals(Tier.S6_BALANCED, Tier.fromId("light"))
        assertEquals(Tier.S6_BALANCED, Tier.fromId("balanced"))
        assertEquals(Tier.S6_QUALITY, Tier.fromId("quality"))
        assertEquals(Tier.S4_BALANCED, Tier.fromId("4s-balanced"))
        assertEquals(Tier.S4_QUALITY, Tier.fromId("4s-quality"))
        assertEquals(Tier.S4_SCNET_ROFORMER, Tier.fromId("scnet-roformer"))
        assertEquals(Tier.S4_SCNET_XL, Tier.fromId("scnet-xl"))
        assertEquals(Tier.S4_SCNET_XL_IHF, Tier.fromId("scnet-xl-ihf"))
    }

    @Test
    fun `카탈로그는 Demucs 4_6과 SCNet-Roformer_XL_XL IHF를 갖는다`() {
        assertEquals(7, Tier.entries.size)
        assertEquals(setOf(StemLayout.FOUR, StemLayout.SIX), Tier.entries.map { it.layout }.toSet())
        assertEquals(setOf(Quality.BALANCED, Quality.QUALITY), Tier.entries.map { it.quality }.toSet())
        assertEquals(
            setOf(
                ModelFamily.HTDEMUCS_4, ModelFamily.HTDEMUCS_6,
                ModelFamily.SCNET_ROFORMER, ModelFamily.SCNET_XL, ModelFamily.SCNET_XL_IHF,
            ),
            Tier.entries.map { it.family }.toSet(),
        )
        assertFalse(Tier.entries.any { it.id == "light" || it.segmentSamples == 131_072 })
        assertEquals(StemLayout.FOUR, Tier.S4_BALANCED.layout)
        assertEquals(ModelFamily.HTDEMUCS_4, Tier.S4_BALANCED.family)
        assertEquals(Quality.QUALITY, Tier.S6_QUALITY.quality)
        assertEquals(ModelFamily.HTDEMUCS_6, Tier.S6_QUALITY.family)
        assertEquals(Tier.S4_SCNET_ROFORMER, Tier.entries.single { it.family == ModelFamily.SCNET_ROFORMER })
        assertEquals(Tier.S4_SCNET_XL, Tier.entries.single { it.family == ModelFamily.SCNET_XL })
        assertEquals(Tier.S4_SCNET_XL_IHF, Tier.entries.single { it.family == ModelFamily.SCNET_XL_IHF })
    }

    @Test
    fun `스템 순서는 export 로그와 같다`() {
        assertEquals(listOf("drums", "bass", "other", "vocals"), StemLayout.FOUR.stemOrder)
        assertEquals(
            listOf("drums", "bass", "other", "vocals", "guitar", "piano"),
            StemLayout.SIX.stemOrder,
        )
        assertEquals(
            listOf(Stem.DRUMS, Stem.BASS, Stem.OTHER, Stem.VOCAL),
            StemLayout.FOUR.stemOrder.map { Stem.fromFileName(it) },
        )
        assertEquals(
            listOf(Stem.DRUMS, Stem.BASS, Stem.OTHER, Stem.VOCAL, Stem.GUITAR, Stem.PIANO),
            StemLayout.SIX.stemOrder.map { Stem.fromFileName(it) },
        )
        assertEquals(StemLayout.FOUR.stemOrder, Tier.S4_BALANCED.stemOrder)
        assertEquals(StemLayout.SIX.stemOrder, Tier.S6_QUALITY.stemOrder)
        assertEquals(StemLayout.FOUR.stemOrder, Tier.S4_SCNET_ROFORMER.stemOrder)
    }

    @Test
    fun `화면 목록은 AI OFF와 같은 Stem 순서다`() {
        assertEquals(
            listOf(Stem.VOCAL, Stem.DRUMS, Stem.BASS, Stem.OTHER),
            StemLayout.FOUR.displayStems,
        )
        assertEquals(Stem.entries, StemLayout.SIX.displayStems)
        assertEquals(StemLayout.FOUR.displayStems, Tier.S4_QUALITY.displayStems)
        assertEquals(Stem.entries, Tier.S6_QUALITY.displayStems)
    }

    @Test
    fun `6스템 온디스크 파일명은 기존 경로를 유지한다`() {
        assertEquals("model-6s.onnx", Tier.S6_BALANCED.fileName)
        assertEquals("model-6s.onnx", Tier.S6_QUALITY.fileName)
        assertEquals("balanced", Tier.S6_BALANCED.id)
        assertEquals("quality", Tier.S6_QUALITY.id)
        assertEquals("model-4s.onnx", Tier.S4_BALANCED.fileName)
        assertEquals("model-scnet-roformer.onnx", Tier.S4_SCNET_ROFORMER.fileName)
        assertEquals("model-scnet-xl.onnx", Tier.S4_SCNET_XL.fileName)
        assertEquals("model-scnet-xl-ihf.onnx", Tier.S4_SCNET_XL_IHF.fileName)
        assertEquals(Quality.BALANCED.segmentSamples, Tier.S4_SCNET_ROFORMER.segmentSamples)
        assertEquals(Quality.BALANCED.segmentSamples, Tier.S4_SCNET_XL.segmentSamples)
        assertEquals(Quality.BALANCED.segmentSamples, Tier.S4_SCNET_XL_IHF.segmentSamples)
        assertEquals(StemLayout.FOUR, Tier.S4_SCNET_XL.layout)
        assertEquals("Roformer", Tier.S4_SCNET_ROFORMER.cardTitle)
        assertEquals("SCNet-Roformer", Tier.S4_SCNET_ROFORMER.chipLabel)
        assertEquals("XL", Tier.S4_SCNET_XL.cardTitle)
        assertEquals("XL IHF", Tier.S4_SCNET_XL_IHF.cardTitle)
        assertEquals("SCNet XL", Tier.S4_SCNET_XL.chipLabel)
        assertEquals("SCNet XL IHF", Tier.S4_SCNET_XL_IHF.chipLabel)
        assertEquals("4스템", Tier.S4_BALANCED.chipLabel)
        assertTrue(Tier.S4_SCNET_XL.sha256 != "0".repeat(64))
        assertTrue(Tier.S4_SCNET_XL_IHF.sha256 != "0".repeat(64))
        assertTrue(Tier.entries.all { it.url.contains("/model-v3/") })
    }

    @Test
    fun `SHA-256 핀은 64자 hex다`() {
        val hex = Regex("[0-9a-f]{64}")
        Tier.entries.forEach { tier ->
            assertTrue("${tier.id}: ${tier.sha256}", hex.matches(tier.sha256))
        }
    }
}
