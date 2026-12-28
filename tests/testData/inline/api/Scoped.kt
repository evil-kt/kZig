package api
import kzig.*

inline fun <R> withCell(value: Int, block: (SelfHostMemoryRef<Int>) -> R): R {
    val cell = SelfHostMemory.alloc(value)
    try {
        return block(cell)
    } finally {
        SelfHostMemory.free(cell)
    }
}

inline fun <T, R> foldPair(a: T, b: T, transform: (T, T) -> R) = transform(a, b)
inline fun <T> isolatedCopy(value: T, action: (T) -> Int) =
    arena(input = value) { snapshot -> action(snapshot) }
