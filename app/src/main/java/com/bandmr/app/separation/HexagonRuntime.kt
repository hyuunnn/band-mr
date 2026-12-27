package com.bandmr.app.separation

import android.content.Context
import android.util.Log
import com.bandmr.app.io.FilePromote
import java.io.File

/**
 * APK `assets/htp/`에 번들된 Qualcomm Hexagon DSP 스켈레톤(`libggml-htp-v*.so`)을
 * `filesDir/htp/`로 추출한다. FastRPC(`cdsprpcd`)는 APK 내부 압축 자산이 아니라 실제 파일시스템
 * 경로(`GGML_HEXAGON_LIBHTP_DIR`)를 읽으므로 첫 사용 전 추출이 필요하다.
 *
 * Hexagon SDK 없이 빌드된 로컬 개발 APK에는 `assets/htp/`가 비어 있어 [ensureExtracted]가 false를 반환한다.
 */
internal object HexagonRuntime {
    private const val TAG = "HexagonRuntime"
    private const val ASSET_DIR = "htp"
    private const val STAMP_FILE = ".extracted_version"
    private val lock = Any()

    fun dir(context: Context): File = File(context.filesDir, ASSET_DIR)

    internal fun isSkelFileName(name: String): Boolean =
        name.startsWith("libggml-htp-") && name.endsWith(".so")

    internal fun hasSkelFiles(directory: File): Boolean =
        directory.listFiles { f -> f.isFile && isSkelFileName(f.name) && f.length() > 0L }
            ?.isNotEmpty() == true

    /**
     * 번들된 HTP 스켈레톤이 있으면 `filesDir/htp/`에 최신 버전으로 준비하고 true를 반환한다.
     * 번들이 없거나 추출에 실패하면 false를 반환한다.
     */
    fun ensureExtracted(context: Context): Boolean = synchronized(lock) {
        val assetNames = runCatching {
            context.assets.list(ASSET_DIR)?.filter(::isSkelFileName).orEmpty()
        }.getOrDefault(emptyList())
        if (assetNames.isEmpty()) return false

        val outDir = dir(context)
        val versionStamp = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.longVersionCode}:${info.lastUpdateTime}:${assetNames.sorted().joinToString(",")}"
        }.getOrDefault(assetNames.sorted().joinToString(","))

        val stampFile = File(outDir, STAMP_FILE)
        if (stampFile.isFile && runCatching { stampFile.readText() }.getOrNull() == versionStamp &&
            assetNames.all { File(outDir, it).let { f -> f.isFile && f.length() > 0L } }
        ) {
            return true
        }

        return runCatching {
            outDir.mkdirs()
            for (name in assetNames) {
                val part = File(outDir, "$name.part")
                try {
                    context.assets.open("$ASSET_DIR/$name").use { input ->
                        part.outputStream().use { output -> input.copyTo(output) }
                    }
                    FilePromote.file(part, File(outDir, name))
                } finally {
                    if (part.exists()) part.delete()
                }
            }
            // 이전 버전에만 있던 스켈레톤이나 잔여 임시 파일을 정리한다.
            outDir.listFiles()?.forEach { f ->
                if (f.name != STAMP_FILE && f.name !in assetNames) f.delete()
            }
            stampFile.writeText(versionStamp)
            hasSkelFiles(outDir)
        }.onFailure { e ->
            Log.w(TAG, "Hexagon HTP 스켈레톤 추출 실패", e)
        }.getOrDefault(false)
    }
}
