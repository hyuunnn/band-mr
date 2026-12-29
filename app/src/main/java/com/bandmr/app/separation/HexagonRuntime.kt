package com.bandmr.app.separation

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.bandmr.app.io.FilePromote
import java.io.File

/**
 * APK `assets/htp/`에 번들된 Qualcomm Hexagon DSP 스켈레톤(`libggml-htp-v<arch>.so`) 중
 * 현재 기기 아키텍처에 맞는 1종을 `filesDir/htp/`로 추출한다. FastRPC(`cdsprpcd`)는 APK 내부
 * 자산이 아니라 실제 파일시스템 경로(`GGML_HEXAGON_LIBHTP_DIR`)를 읽으므로 분리 직전 추출이 필요하다.
 *
 * Hexagon SDK 없이 빌드된 로컬 개발 APK에는 `assets/htp/`가 비어 있어 [hasBundledSkel]·[ensureExtracted]가
 * false를 반환한다.
 */
internal object HexagonRuntime {
    private const val TAG = "HexagonRuntime"
    private const val ASSET_DIR = "htp"
    private const val STAMP_FILE = ".extracted_version"
    private val lock = Any()

    fun dir(context: Context): File = File(context.filesDir, ASSET_DIR)

    internal fun skelFileName(arch: Int): String = "libggml-htp-v$arch.so"

    internal fun hasSkelFile(directory: File, arch: Int): Boolean {
        if (arch <= 0) return false
        val f = File(directory, skelFileName(arch))
        return f.isFile && f.length() > 0L
    }

    /**
     * APK `assets/htp/`에 [arch]용 스켈레톤이 번들돼 있는지 파일 추출 없이 확인한다.
     */
    fun hasBundledSkel(context: Context, arch: Int): Boolean {
        if (arch <= 0) return false
        val target = skelFileName(arch)
        return runCatching {
            context.assets.list(ASSET_DIR)?.contains(target) == true
        }.getOrDefault(false)
    }

    /**
     * [arch]용 번들 HTP 스켈레톤이 있으면 `filesDir/htp/`에 최신 버전으로 준비하고 true를 반환한다.
     * 번들이 없거나 추출에 실패하면 false를 반환한다.
     */
    fun ensureExtracted(context: Context, arch: Int): Boolean = synchronized(lock) {
        if (!hasBundledSkel(context, arch)) return false

        val fileName = skelFileName(arch)
        val outDir = dir(context)
        val versionStamp = runCatching {
            val info = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
            "${info.longVersionCode}:${info.lastUpdateTime}:$fileName"
        }.getOrDefault(fileName)

        val stampFile = File(outDir, STAMP_FILE)
        if (stampFile.isFile && runCatching { stampFile.readText() }.getOrNull() == versionStamp &&
            hasSkelFile(outDir, arch)
        ) {
            return true
        }

        return runCatching {
            outDir.mkdirs()
            val part = File(outDir, "$fileName.part")
            try {
                context.assets.open("$ASSET_DIR/$fileName").use { input ->
                    part.outputStream().use { output -> input.copyTo(output) }
                }
                FilePromote.file(part, File(outDir, fileName))
            } finally {
                if (part.exists()) part.delete()
            }
            // 이전 버전·다른 아키텍처 스켈레톤이나 잔여 임시 파일을 정리한다.
            outDir.listFiles()?.forEach { f ->
                if (f.name != STAMP_FILE && f.name != fileName) f.delete()
            }
            stampFile.writeText(versionStamp)
            hasSkelFile(outDir, arch)
        }.onFailure { e ->
            Log.w(TAG, "Hexagon HTP 스켈레톤 추출 실패", e)
        }.getOrDefault(false)
    }
}
