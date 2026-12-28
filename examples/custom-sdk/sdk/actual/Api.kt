package kotlin.samples

internal fun hiddenDouble(value: Int): Int = value + value

public actual fun Int.twicePlus(y: Int): Int = hiddenDouble(this) + y
public actual val Int.squared: Int get() = this * this
