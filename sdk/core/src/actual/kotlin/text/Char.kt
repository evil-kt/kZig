package kotlin.text

public actual fun Char.isHighSurrogate(): Boolean = code >= 0xd800 && code <= 0xdbff
public actual fun Char.isLowSurrogate(): Boolean = code >= 0xdc00 && code <= 0xdfff
public actual fun Char.isISOControl(): Boolean = code <= 0x1f || code >= 0x7f && code <= 0x9f

@PublishedApi
internal actual fun checkRadix(radix: Int): Int {
    if (radix < 2 || radix > 36) throw IllegalArgumentException("radix must be in 2..36")
    return radix
}
