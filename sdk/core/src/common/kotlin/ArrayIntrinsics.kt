// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: libraries/stdlib/src/kotlin/ArrayIntrinsics.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2024 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package kotlin

/**
 * Returns an empty array of the specified type [T].
 */
@Suppress("REIFIED_TYPE_PARAMETER_NO_INLINE")
public expect fun <reified T> emptyArray(): Array<T>
