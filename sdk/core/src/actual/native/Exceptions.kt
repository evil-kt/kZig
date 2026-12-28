// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.
// Original: kotlin-native/runtime/src/main/kotlin/kotlin/Exceptions.kt @ 9e595e8c8769c928d75875e38cf9daa27f10105e
/*
 * Copyright 2010-2018 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license
 * that can be found in the LICENSE file.
 */

package kotlin

public actual open class OutOfMemoryError : Error {

    public actual constructor() : super()

    public actual constructor(message: String?) : super(message)
}
