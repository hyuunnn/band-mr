package com.bandmr.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LicenseNoticeTest {

    @Test
    fun `링크는 주소를 남기고 강조와 코드 기호는 지운다`() {
        assertEquals(
            "GPL-3.0+ 고지 (https://example.com) model.onnx",
            stripInlineMarkdown("**GPL-3.0+** [고지](https://example.com) `model.onnx`"),
        )
        assertEquals("https://example.com", stripInlineMarkdown("[https://example.com](https://example.com)"))
    }

    @Test
    fun `제목 문단 목록 코드 블록을 나눈다`() {
        val blocks = parseNoticeMarkdown(
            """
            # 제목

            첫 줄
            이어진 줄

            - 항목
            ```
            MIT License

              들여쓰기
            ```
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                NoticeBlock.Heading("제목"),
                NoticeBlock.Paragraph("첫 줄 이어진 줄"),
                NoticeBlock.Bullet("항목"),
                NoticeBlock.Preformatted("MIT License\n\n  들여쓰기"),
            ),
            blocks,
        )
    }

    @Test
    fun `저장소 고지는 모든 모델 항목을 마크다운 기호 없이 보여 준다`() {
        val blocks = parseNoticeMarkdown(File("../THIRD_PARTY_NOTICES.md").readText())
        val headings = blocks.filterIsInstance<NoticeBlock.Heading>().map { it.text }
        listOf("Demucs", "SCNet-Roformer", "ONNX Runtime", "Beat This!", "ChordMini", "Chord-CNN-LSTM", "NewPipeExtractor").forEach { name ->
            assertTrue("$name 항목 없음: $headings", headings.any { name in it })
        }
        assertTrue(blocks.any { it is NoticeBlock.Preformatted && it.text.startsWith("MIT License") })
        val prose = blocks.filter { it !is NoticeBlock.Preformatted }.joinToString("\n") { it.text }
        assertFalse(
            prose.contains("```") ||
                prose.contains("](") ||
                prose.contains("**") ||
                Regex("""(?<!\w)\*(?!\s)[^*\n]+(?<!\s)\*(?!\w)""").containsMatchIn(prose),
        )
    }

    @Test
    fun `라이선스 전문은 빈 줄 기준으로 나누고 줄바꿈을 유지한다`() {
        val blocks = splitPlainText("A\r\n  B\r\n\r\n\r\nC\n")
        assertEquals(listOf(NoticeBlock.Preformatted("A\n  B"), NoticeBlock.Preformatted("C")), blocks)
        assertTrue(splitPlainText(File("../LICENSE").readText()).first().text.contains("GNU GENERAL PUBLIC LICENSE"))
    }
}
