package com.bandmr.app.ui.settings

/**
 * 라이선스 화면의 표시 단위. 저장소 루트의 `THIRD_PARTY_NOTICES.md`·`LICENSE`를
 * 빌드 때 assets로 복사해 그대로 읽으므로, 고지는 저장소 문서 한 곳만 고치면 된다.
 */
sealed interface NoticeBlock {
    val text: String

    data class Heading(override val text: String) : NoticeBlock
    data class Paragraph(override val text: String) : NoticeBlock
    data class Bullet(override val text: String) : NoticeBlock
    /** 줄바꿈과 들여쓰기를 그대로 보여 줄 원문(라이선스 전문, 코드 블록) */
    data class Preformatted(override val text: String) : NoticeBlock
}

private val linkPattern = Regex("""\[([^\]]+)]\(([^)]+)\)""")

/** 마크다운 강조·코드·링크 기호를 지운다. 링크는 주소가 보이도록 `글자 (주소)`로 남긴다 */
internal fun stripInlineMarkdown(line: String): String =
    linkPattern.replace(line) { m ->
        val (label, url) = m.destructured
        if (label == url) url else "$label ($url)"
    }.replace("**", "").replace("`", "")

/** `THIRD_PARTY_NOTICES.md`의 제목·문단·목록·코드 블록만 해석한다 */
internal fun parseNoticeMarkdown(markdown: String): List<NoticeBlock> {
    val blocks = mutableListOf<NoticeBlock>()
    val paragraph = mutableListOf<String>()
    val code = mutableListOf<String>()
    var inCode = false

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) blocks += NoticeBlock.Paragraph(paragraph.joinToString(" "))
        paragraph.clear()
    }

    for (raw in markdown.lineSequence()) {
        val line = raw.trimEnd()
        if (line.trimStart().startsWith("```")) {
            if (inCode) {
                blocks += NoticeBlock.Preformatted(code.joinToString("\n").trim('\n'))
                code.clear()
            } else {
                flushParagraph()
            }
            inCode = !inCode
            continue
        }
        when {
            inCode -> code += line
            line.isBlank() -> flushParagraph()
            line.startsWith("#") -> {
                flushParagraph()
                blocks += NoticeBlock.Heading(stripInlineMarkdown(line.trimStart('#').trim()))
            }
            line.startsWith("- ") -> {
                flushParagraph()
                blocks += NoticeBlock.Bullet(stripInlineMarkdown(line.removePrefix("- ").trim()))
            }
            else -> paragraph += stripInlineMarkdown(line.trim())
        }
    }
    if (inCode && code.isNotEmpty()) blocks += NoticeBlock.Preformatted(code.joinToString("\n").trim('\n'))
    flushParagraph()
    return blocks
}

/** 일반 텍스트 라이선스 전문을 빈 줄 기준으로 나눈다. 목록이 한 번에 긴 텍스트를 그리지 않게 한다 */
internal fun splitPlainText(text: String): List<NoticeBlock> =
    text.replace("\r\n", "\n")
        .split(Regex("\n\\s*\n"))
        .map { it.trimEnd() }
        .filter { it.isNotBlank() }
        .map { NoticeBlock.Preformatted(it) }
