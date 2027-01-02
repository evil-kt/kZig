// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: libraries/stdlib/native-wasm/src/kotlin/Assertions.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2021 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package kotlin


/**
 * Throws an [AssertionError] if the [value] is false.
 */
internal expect fun assert(value: Boolean)

/**
 * Throws an [AssertionError] calculated by [lazyMessage] if the [value] is false.
 */
internal expect fun assert(value: Boolean, lazyMessage: () -> Any)
