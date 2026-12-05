package com.bandmr.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 서드파티 고지와 앱 자체 라이선스(GPL-3.0) 전문. assets는 빌드 때 저장소 루트에서 복사한다 */
@Composable
fun LicensesScreen() {
    val assets = LocalContext.current.assets
    var blocks by remember { mutableStateOf<List<NoticeBlock>?>(null) }
    LaunchedEffect(Unit) {
        blocks = withContext(Dispatchers.IO) {
            runCatching {
                val notices = assets.open(NOTICES_ASSET).bufferedReader().use { it.readText() }
                val license = assets.open(LICENSE_ASSET).bufferedReader().use { it.readText() }
                parseNoticeMarkdown(notices) +
                    NoticeBlock.Heading("밴드 MR 라이선스 (GPL-3.0 전문)") +
                    splitPlainText(license)
            }.getOrElse {
                listOf(NoticeBlock.Paragraph("고지를 불러오지 못했어요. 저장소의 THIRD_PARTY_NOTICES.md에서 확인할 수 있어요."))
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        val loaded = blocks
        if (loaded == null) {
            Text("불러오는 중…", Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium)
        } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(loaded) { NoticeBlockText(it) }
            }
        }
    }
}

@Composable
private fun NoticeBlockText(block: NoticeBlock) {
    when (block) {
        is NoticeBlock.Heading -> Text(block.text, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
        is NoticeBlock.Paragraph -> Text(block.text, style = MaterialTheme.typography.bodyMedium)
        is NoticeBlock.Bullet -> Text("• ${block.text}", style = MaterialTheme.typography.bodyMedium)
        is NoticeBlock.Preformatted -> Text(
            block.text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal const val NOTICES_ASSET = "THIRD_PARTY_NOTICES.md"
internal const val LICENSE_ASSET = "LICENSE"
