package api
import kzig.*

inline fun <@kzig.AllowAnyBound R> withCell(value: Int, block: (SelfHostMemoryRef<Int>) -> R): R {
    val cell = SelfHostMemory.alloc(value)
    try {
        return block(cell)
    } finally {
        SelfHostMemory.free(cell)
    }
}

inline fun <@kzig.AllowAnyBound T, @kzig.AllowAnyBound R> foldPair(a: T, b: T, transform: (T, T) -> R) = transform(a, b)
inline fun <@kzig.AllowAnyBound T> isolatedCopy(value: T, action: (T) -> Int) =
    arena(input = value) { snapshot -> action(snapshot) }
