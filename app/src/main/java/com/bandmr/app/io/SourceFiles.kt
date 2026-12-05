package com.bandmr.app.io

import android.content.Context
import java.io.File

/** 유튜브에서 받은 원본 위치. 임포트·곡 삭제·시작 정리가 같은 경로를 본다. */
object SourceFiles {

    private const val DIR = "sources"

    fun dir(context: Context): File = File(context.filesDir, DIR)
}
