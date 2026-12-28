// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: kotlin-native/runtime/src/main/kotlin/kotlin/String.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package kotlin


@Suppress("NOTHING_TO_INLINE")
public actual inline operator fun String?.plus(other: Any?): String =
        (this ?: "null").plus(other?.toString() ?: "null")

@Suppress("NOTHING_TO_INLINE")
public actual inline fun Any?.toString(): String = this?.toString() ?: "null"
