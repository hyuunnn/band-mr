package com.bandmr.app.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 사전 계산된 트위들 테이블을 쓰는 radix-4/2 FFT (in-place) */
class Fft(private val n: Int) {

    private val isPowerOf4: Boolean
    private val cosTable: FloatArray
    private val sinTable: FloatArray
    private val rev = IntArray(n)

    init {
        require(n and (n - 1) == 0 && n >= 4) { "FFT 크기는 2의 거듭제곱" }
        var bits = 0
        while (1 shl bits < n) bits++
        isPowerOf4 = (bits and 1) == 0
        val tableSize = if (isPowerOf4) 3 * n / 4 else n / 2
        cosTable = FloatArray(tableSize)
        sinTable = FloatArray(tableSize)
        for (i in 0 until tableSize) {
            cosTable[i] = cos(2.0 * PI * i / n).toFloat()
            sinTable[i] = sin(2.0 * PI * i / n).toFloat()
        }
        if (isPowerOf4) {
            val digits = bits shr 1
            for (i in 0 until n) {
                var r = 0
                var v = i
                for (d in 0 until digits) {
                    r = (r shl 2) or (v and 3)
                    v = v ushr 2
                }
                rev[i] = r
            }
        } else {
            for (i in 0 until n) {
                var r = 0
                for (b in 0 until bits) if ((i and (1 shl b)) != 0) r = r or (1 shl (bits - 1 - b))
                rev[i] = r
            }
        }
    }

    /** 역변환은 1/n 스케일까지 적용. IFFT(X) = conj(FFT(conj(X))) / n 으로 정·역변환 루프를 통합한다. */
    fun run(re: FloatArray, im: FloatArray, inverse: Boolean) {
        if (inverse) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = -im[j]; im[j] = -ti
                } else if (j == i) {
                    im[i] = -im[i]
                }
            }
        } else {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
        }

        if (isPowerOf4) {
            runRadix4Forward(re, im)
        } else {
            runRadix2Forward(re, im)
        }

        if (inverse) {
            val invN = 1f / n
            val negInvN = -invN
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= negInvN
            }
        }
    }

    private fun runRadix4Forward(re: FloatArray, im: FloatArray) {
        val cosT = cosTable
        val sinT = sinTable
        // 첫 패스(size=4): 트위들이 모두 1이라 덧셈·뺄셈만 수행
        var idx = 0
        while (idx < n) {
            val r0 = re[idx];     val i0 = im[idx]
            val r1 = re[idx + 1]; val i1 = im[idx + 1]
            val r2 = re[idx + 2]; val i2 = im[idx + 2]
            val r3 = re[idx + 3]; val i3 = im[idx + 3]

            val a0r = r0 + r2; val a0i = i0 + i2
            val a1r = r0 - r2; val a1i = i0 - i2
            val a2r = r1 + r3; val a2i = i1 + i3
            val a3r = r1 - r3; val a3i = i1 - i3

            re[idx]     = a0r + a2r; im[idx]     = a0i + a2i
            re[idx + 1] = a1r + a3i; im[idx + 1] = a1i - a3r
            re[idx + 2] = a0r - a2r; im[idx + 2] = a0i - a2i
            re[idx + 3] = a1r - a3i; im[idx + 3] = a1i + a3r
            idx += 4
        }

        var q = 4
        while (q < n) {
            val size = q shl 2
            val step = n / size
            val q2 = q shl 1
            val q3 = q + q2
            var start = 0
            while (start < n) {
                var k1 = 0
                var i0 = start
                val end0 = start + q
                while (i0 < end0) {
                    val k2 = k1 shl 1
                    val k3 = k1 + k2
                    val c1 = cosT[k1]; val s1 = sinT[k1]
                    val c2 = cosT[k2]; val s2 = sinT[k2]
                    val c3 = cosT[k3]; val s3 = sinT[k3]

                    val i1 = i0 + q
                    val i2 = i0 + q2
                    val i3 = i0 + q3

                    val r0 = re[i0]; val im0 = im[i0]
                    val x1r = re[i1]; val x1i = im[i1]
                    val x2r = re[i2]; val x2i = im[i2]
                    val x3r = re[i3]; val x3i = im[i3]

                    val t1r = x1r * c1 + x1i * s1; val t1i = x1i * c1 - x1r * s1
                    val t2r = x2r * c2 + x2i * s2; val t2i = x2i * c2 - x2r * s2
                    val t3r = x3r * c3 + x3i * s3; val t3i = x3i * c3 - x3r * s3

                    val a0r = r0 + t2r; val a0i = im0 + t2i
                    val a1r = r0 - t2r; val a1i = im0 - t2i
                    val a2r = t1r + t3r; val a2i = t1i + t3i
                    val a3r = t1r - t3r; val a3i = t1i - t3i

                    re[i0] = a0r + a2r; im[i0] = a0i + a2i
                    re[i1] = a1r + a3i; im[i1] = a1i - a3r
                    re[i2] = a0r - a2r; im[i2] = a0i - a2i
                    re[i3] = a1r - a3i; im[i3] = a1i + a3r

                    k1 += step
                    i0++
                }
                start += size
            }
            q = size
        }
    }

    private fun runRadix2Forward(re: FloatArray, im: FloatArray) {
        val cosT = cosTable
        val sinT = sinTable
        var size = 2
        while (size <= n) {
            val half = size shr 1
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (off in start until start + half) {
                    val other = off + half
                    val c = cosT[k]
                    val s = sinT[k]
                    val tre = re[other] * c + im[other] * s
                    val tim = im[other] * c - re[other] * s
                    re[other] = re[off] - tre
                    im[other] = im[off] - tim
                    re[off] += tre
                    im[off] += tim
                    k += step
                }
                start += size
            }
            size = size shl 1
        }
    }
}
