// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: kotlin-native/runtime/src/main/kotlin/kotlin/CharCode.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2021 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package kotlin

/**
 * Creates a Char with the specified [code].
 *
 * @sample samples.text.Chars.charFromCode
 */
@SinceKotlin("1.5")
@kotlin.internal.InlineOnly
public actual inline fun Char(code: UShort): Char {
    return code.toInt().toChar()
}
