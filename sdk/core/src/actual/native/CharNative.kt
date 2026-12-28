// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: kotlin-native/runtime/src/main/kotlin/kotlin/text/CharNative.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2021 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package kotlin.text


private val digits = intArrayOf(
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9,
        -1, -1, -1, -1, -1, -1, -1,
        10, 11, 12, 13, 14, 15, 16, 17, 18, 19,
        20, 21, 22, 23, 24, 25, 26, 27, 28, 29,
        30, 31, 32, 33, 34, 35,
        -1, -1, -1, -1, -1, -1,
        10, 11, 12, 13, 14, 15, 16, 17, 18, 19,
        20, 21, 22, 23, 24, 25, 26, 27, 28, 29,
        30, 31, 32, 33, 34, 35
)

internal actual fun digitOf(char: Char, radix: Int): Int = when {
    char >= '0' && char <= 'z' -> digits[char - '0']
    char < '\u0080' -> -1
    char >= '\uFF21' && char <= '\uFF3A' -> char - '\uFF21' + 10 // full-width latin capital letter
    char >= '\uFF41' && char <= '\uFF5A' -> char - '\uFF41' + 10 // full-width latin small letter
    else -> digitToIntImpl(char.code)
}.let { if (it >= radix) -1 else it }
