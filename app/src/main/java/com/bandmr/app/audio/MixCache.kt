package com.bandmr.app.audio

import android.content.Context
import android.net.Uri
import com.bandmr.app.io.FilePromote
import com.bandmr.app.separation.AudioDecode
import java.io.File

/**
 * 오디오 파이프라인 전체(캐시·분리·재생·내보내기)가 공유하는 샘플레이트.
 * MixCache WAV와 Demucs 스템 WAV는 모두 이 레이트로 생성되며, 불일치 입력은
 * 재생([StemMixPlayer])·내보내기([Exporter])에서 제외된다 — 프레임 수학 불일치 방지.
 */
const val PIPELINE_SAMPLE_RATE = 44_100

/**
 * 원본 곡의 디코딩 캐시. 압축 원본(content://)을 그 자리에서 스트리밍하지 않고,
 * 일부 기기(MediaCodec 비동기 경로가 불안정한 Android 16 펌웨어 등)에서도 재생이 보장되도록
 * 가져온 시점/첫 재생 시 44.1kHz 스테레오 PCM16 WAV로 변환해 앱 내부 저장소에 둔다.
 */
object MixCache {

    private const val DIR = "mixcache"

    /** 캐시 루트. 용량 집계·정리(설정 화면)와 고아 정리가 같은 경로를 보게 한다 */
    fun dir(context: Context): File = File(context.filesDir, DIR)

    fun cacheFile(context: Context, songId: Long): File =
        File(dir(context), "$songId.wav")

    /**
     * 파형 막대 캐시 파일. `<songId>.peaks`라서 [delete]·cleanUpOrphans의
     * `substringBefore('.')` 규칙이 같은 songId로 인식한다.
     */
    fun peaksFile(context: Context, songId: Long): File =
        File(dir(context), "$songId.peaks")

    fun delete(context: Context, songId: Long) {
        cacheFile(context, songId).delete()
        peaksFile(context, songId).delete()
    }

    // 곡 추가·유튜브 추가·재생·파형·분리·내보내기가 같은 곡을 동시에 디코딩하지 않도록 곡 단위 직렬화
    private val locks = java.util.concurrent.ConcurrentHashMap<Long, Any>()

    /**
     * [sourceUri]를 디코딩해 `mixcache/<songId>.wav`로 저장한다.
     * 완료까지 수 초가 걸릴 수 있으므로 반드시 IO 디스패처에서 호출할 것.
     * 이미 캐시가 있으면(또는 다른 스레드가 방금 만들었으면) 즉시 반환한다.
     *
     * 디코딩 결과를 `.part`에 WAV로 곧바로 쓴다(중간 raw 파일 없음 — 쓰기량·피크 절반).
     * 헤더 크기 필드는 [WavWriter]가 close 시 패치하므로 총 길이를 미리 알 필요가 없다.
     * 승격([FilePromote])은 반드시 close 뒤에 일어나야 한다(헤더 패치 완료 후 공개).
     *
     * @return 캐시된 WAV 파일 (총 프레임 수는 [WavReader]로 확인)
     */
    fun prepare(
        context: Context,
        songId: Long,
        sourceUri: Uri,
        checkCancelled: () -> Unit = {},
    ): File {
        checkCancelled()
        val lock = locks.computeIfAbsent(songId) { Any() }
        synchronized(lock) {
            checkCancelled()
            val final = cacheFile(context, songId)
            if (final.exists()) return final
            val dir = dir(context).apply { mkdirs() }
            val part = File(dir, "${final.name}.part")
            try {
                decodeToWav(context, sourceUri, part, checkCancelled)
                checkCancelled()
                FilePromote.file(part, final)
                return final
            } finally {
                // 성공 시 part는 이미 final로 rename됨. 실패 시 남은 부분 파일을
                // final로 승격하면 손상 캐시가 재생에 쓰이므로 반드시 삭제만 한다.
                part.delete()
            }
        }
    }

    /** 닫힌 WAV의 프레임 수를 반환한다. 호출자가 임시 파일 정리와 승격을 맡는다. */
    internal fun decodeToWav(
        context: Context,
        sourceUri: Uri,
        part: File,
        checkCancelled: () -> Unit,
    ): Long {
        val frames = WavWriter.create(part, PIPELINE_SAMPLE_RATE).use { writer ->
            AudioDecode.decodeTo44kStereo(context, sourceUri, checkCancelled) { buf, n ->
                writer.writeShorts(buf, n)
            }
        }
        // 헤더만 있는 WAV도 WavReader가 열 수 있으므로 빈 오디오는 승격 전에 거부한다.
        check(frames > 0) { "곡에서 소리를 찾지 못했습니다 (빈 오디오)" }
        return frames
    }
}
