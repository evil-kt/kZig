package example.args

fun main(args: Array<String>): Int {
    println("count=${args.size}")
    for (i in 0 until args.size) {
        val text = args[i]
        println("$i[${text.length}]=$text")
    }
    return 0
}
