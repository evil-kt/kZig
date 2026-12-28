package app

import kzig.CStruct
import model.Header

@CStruct data class Packet(val header: Header, val body: Int)

fun read(packet: Packet): Int = packet.header.id
