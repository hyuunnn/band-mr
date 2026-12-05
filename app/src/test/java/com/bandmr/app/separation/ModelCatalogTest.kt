package com.bandmr.app.separation

import com.bandmr.app.data.Stem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelCatalogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `등록되지 않은 모델 id는 findById가 null이고 fromId는 Demucs 6스템으로 읽는다`() {
        for (unknown in listOf(null, "", "unknown")) {
            assertNull(Tier.findById(unknown))
            assertEquals(Tier.DEMUCS_6, Tier.fromId(unknown))
        }
        assertEquals(Tier.DEMUCS_6, Tier.findById("demucs-6s"))
        assertEquals(Tier.DEMUCS_4, Tier.findById("demucs-4s"))
        assertEquals(Tier.SCNET_ROFORMER, Tier.findById("scnet-roformer"))
        assertEquals(Tier.DEMUCS_6, Tier.fromId("demucs-6s"))
        assertEquals(Tier.DEMUCS_4, Tier.fromId("demucs-4s"))
        assertEquals(Tier.SCNET_ROFORMER, Tier.fromId("scnet-roformer"))
    }

    @Test
    fun `모델 세 개는 262144프레임 구간으로 분리한다`() {
        assertEquals(listOf(Tier.DEMUCS_4, Tier.DEMUCS_6, Tier.SCNET_ROFORMER), Tier.entries)
        assertEquals(StemLayout.FOUR, Tier.DEMUCS_4.layout)
        assertEquals(StemLayout.SIX, Tier.DEMUCS_6.layout)
        assertEquals(StemLayout.FOUR, Tier.SCNET_ROFORMER.layout)
        assertTrue(Tier.entries.all { it.segmentSamples == 262_144 })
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
        assertEquals(StemLayout.FOUR.stemOrder, Tier.DEMUCS_4.stemOrder)
        assertEquals(StemLayout.SIX.stemOrder, Tier.DEMUCS_6.stemOrder)
        assertEquals(StemLayout.FOUR.stemOrder, Tier.SCNET_ROFORMER.stemOrder)
    }

    @Test
    fun `화면 목록은 AI OFF와 같은 Stem 순서다`() {
        assertEquals(
            listOf(Stem.VOCAL, Stem.DRUMS, Stem.BASS, Stem.OTHER),
            StemLayout.FOUR.displayStems,
        )
        assertEquals(Stem.entries, StemLayout.SIX.displayStems)
    }

    @Test
    fun `이전 모델 스템 디렉터리는 실제 파일로 4스템과 6스템을 구분한다`() {
        val fourDir = tmp.newFolder("stems-4")
        listOf("drums", "bass", "other", "vocals").forEach { File(fourDir, "$it.wav").writeText("wav") }
        assertEquals(StemLayout.FOUR, StemFiles.detectLayout(fourDir))

        val sixDir = tmp.newFolder("stems-6")
        listOf("drums", "bass", "other", "vocals", "guitar", "piano").forEach { File(sixDir, "$it.wav").writeText("wav") }
        assertEquals(StemLayout.SIX, StemFiles.detectLayout(sixDir))

        assertEquals(StemLayout.FOUR, StemFiles.detectLayout(tmp.newFolder("stems-empty")))
    }

    @Test
    fun `모델 경로와 표시 이름과 릴리스 URL이 일치한다`() {
        assertEquals("demucs-6s", Tier.DEMUCS_6.id)
        assertEquals("demucs-4s", Tier.DEMUCS_4.id)
        assertEquals("scnet-roformer", Tier.SCNET_ROFORMER.id)
        assertEquals("model-6s.onnx", Tier.DEMUCS_6.fileName)
        assertEquals("model-4s.onnx", Tier.DEMUCS_4.fileName)
        assertEquals("model-scnet-roformer.onnx", Tier.SCNET_ROFORMER.fileName)
        assertEquals("SCNet-Roformer", Tier.SCNET_ROFORMER.chipLabel)
        assertEquals("4스템", Tier.DEMUCS_4.chipLabel)
        assertEquals("6스템", Tier.DEMUCS_6.chipLabel)
        assertEquals(
            listOf("htdemucs4s-fp32.onnx", "htdemucs6s-fp32.onnx", "scnet-roformer-fp32.onnx"),
            Tier.entries.map { it.url.substringAfter("/model-v4/") },
        )
    }

    @Test
    fun `SHA-256 핀은 64자 hex다`() {
        val hex = Regex("[0-9a-f]{64}")
        Tier.entries.forEach { tier ->
            assertTrue("${tier.id}: ${tier.sha256}", hex.matches(tier.sha256))
        }
    }
}
