package com.bandmr.app.export

import com.bandmr.app.data.Stem
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/**
 * 스템마다 새 목적지 하나를 소유한다. 열기·복사·close 실패나 취소 시 현재 문서만
 * 지우고 앞서 끝난 스템은 보존한다. 성공 개수는 스트림이 닫힌 뒤에만 올린다.
 */
internal suspend fun <T> copyStemFiles(
    dir: File,
    createDestination: (Stem) -> T?,
    openDestination: (T) -> OutputStream?,
    discardDestination: suspend (T) -> Unit,
): Int {
    val sources = mutableListOf<Pair<Stem, InputStream>>()
    try {
        for (stem in Stem.entries) {
            val file = File(dir, "${stem.fileName}.wav")
            if (file.exists()) sources += stem to file.inputStream()
        }
        if (sources.isEmpty()) throw IOException("분리된 스템이 없습니다")
        var count = 0
        for ((stem, input) in sources) {
            coroutineContext.ensureActive()
            val target = createDestination(stem) ?: throw IOException("저장 파일을 만들 수 없습니다")
            withExportDestination(discard = { discardDestination(target) }) {
                coroutineContext.ensureActive()
                val output = openDestination(target) ?: throw IOException("저장 위치를 열 수 없습니다")
                output.use { out -> input.use { it.copyTo(out) } }
                coroutineContext.ensureActive()
            }
            count++
        }
        return count
    } finally {
        sources.forEach { (_, input) -> runCatching { input.close() } }
    }
}
