package kotlin

// The vararg slot has already been materialized with its exact element
// representation by the caller, including the read-only out projection.
@Suppress("UNCHECKED_CAST")
public actual inline fun <reified T> arrayOf(vararg elements: T): Array<T> = elements as Array<T>

public actual inline fun <reified T> arrayOfNulls(size: Int): Array<T?> = Array<T?>(size) { null }

public actual inline fun <reified T> emptyArray(): Array<T> = arrayOf<T>()
