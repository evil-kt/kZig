package pointers

import kzig.*

@CStruct data class Cell(var x: Int, var y: Int)

@NoEscape external fun c_update(cell: SelfHostMemoryRef<Cell>): Int

@CExport
fun round_pointer(cell: SelfHostMemoryRef<Cell>): Int {
    cell.x += 1
    return c_update(cell) + cell.y
}

@CExport
fun write_int(address: SelfHostMemoryRef<Int>, n: Int) {
    address.value = n
}

@CExport
fun nullable(cell: SelfHostMemoryRef<Cell>?): Int =
    if (cell == null) -1 else cell.x

@CExport
fun byte_at(byte: SelfHostMemoryRef<Byte>): Int {
    byte.value = (byte.value.toInt() + 1).toByte()
    return byte.value.toInt()
}

@CExport
fun validate_address(raw: Long): Int = SelfHostMemory.attach<Int>(raw).value

@NoEscape external fun c_peek(@CReadOnly cell: SelfHostMemoryRef<Cell>): Int

@CExport
fun observe_pointer(@CReadOnly cell: SelfHostMemoryRef<Cell>): Int = arena {
    c_peek(cell) + cell.y
}
