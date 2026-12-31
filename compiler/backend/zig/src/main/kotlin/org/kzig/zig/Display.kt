package org.kzig.zig

import org.kzig.ir.*

internal fun Program.displayHelpers(): List<Z> = buildList {
    val pending = linkedSetOf<RecordType>()
    val out = id("out")
    val item = id("item")
    val depth = id("depth")
    val next = depth.op("+", num(1))
    fun show(t: KType, raw: Z): Z {
        val action = when (t) {
            TextType -> out.call("units", raw.group().call("slice"))
            Scalar.USHORT -> out.call("scalar", cast("u32", raw))
            is Scalar -> out.call("scalar", raw)
            is DynamicType -> invoke("kzt_display_dynamic", out, raw, next)
            is RecordType if t.data || t.enumeration -> {
                pending += t
                invoke(name("kzt_display_${t.name}"), out, raw, next)
            }
            is OptionalType -> return ZIf(raw.group().dot("has"), block(show(t.payload, raw.group().dot("payload"))),
                out.call("ascii", string("null")).tried())
            else -> invoke("kzt_unsupported_display", raw)
        }
        return action.tried()
    }
    val type = id("anyerror").op("!", id("void"))
    fun params(t: Z) = listOf("out" to ZPtr(id("kzt_Display")), "item" to t, "depth" to id("u8"))
    val guard = ZIf(depth.op(">=", num(32)), ret(err("RecursiveDisplay")))
    val unsupported = arm(null, ret(err("UnsupportedDisplay")))
    val arms = buildList {
        add(arm(num(0), out.call("ascii", string("null")).tried()))
        for (t in dynamicTypes) add(arm(num(tag(t)), block(show(t, unpack(t, item)))))
        add(unsupported)
    }
    add(ZFn("", "kzt_display_dynamic", params(id("kzt_Dyn")), type,
        block(guard, ZSwitch(item.call("typeId"), arms, true)), public = true))
    var index = 0
    while (index < pending.size) {
        val record = pending.elementAt(index++)
        fun units(text: String) = out.call("units", utf16(text)).tried()
        add(ZFn("", name("kzt_display_${record.name}"), params(ty(record)), type, ZBlock(buildList {
            add(guard)
            if (record.enumeration) {
                val labels = record.enumNames.mapIndexed { i, label -> arm(num(i), units(label)) }
                add(ZSwitch(item.dot("ordinal"), labels + unsupported, true))
            } else {
                if (record.identity) add(ZIf(item.dot("bits").eq(num(0)), ret(out.call("ascii", string("null")))))
                add(units(record.qualifiedName.substringBefore('<').substringAfterLast('.') + "("))
                record.dataFields.forEachIndexed { i, field ->
                    add(units((if (i == 0) "" else ", ") + field.name + "="))
                    add(show(field.type, fieldAccess(record, item, field)))
                }
                add(out.call("ascii", string(")")).tried())
            }
        })))
    }
}
