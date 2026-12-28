data class Point(val x: Int, val y: Int)
@CStruct data class Segment(val from: Point, val to: Point)
fun total(p: Point): Int = p.x + p.y
