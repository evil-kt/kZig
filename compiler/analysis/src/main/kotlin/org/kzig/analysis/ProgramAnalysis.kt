package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** This stage has no K2 dependency. Its input is owned by a single compilation. */
fun analyze(program: Program, options: CompilerOptions): Program {
    RepresentationCheck(program).run()
    val records = LayoutPlanner().plan(program.records, options.defaultCStruct)
    for (signature in program.functions) {
        if (signature.entry || signature.linkage == Linkage.INTERNAL) continue
        for (slot in signature.parameters) {
            val at = slot.source ?: signature.location
            if (slot.cBuffer) {
                val element = (slot.type as SequenceType).element
                if (element == Scalar.UNIT) throw CompilationError(Diagnostic(Stage.IR, "empty C buffer element", at))
                requireC(element, at)
            } else requireC(slot.type, at, parameter = true)
        }
        requireC(signature.result, signature.location)
    }
    val checked = EffectAnalyzer(program.copy(records = records)).analyze()
    checkTasks(checked)
    Lifetimes(checked).check()
    checkPermissions(checked)
    val profile = options.profile
    val placed = if (profile.optimizeTemporaries && !profile.gcStress) Placement(checked).optimize() else checked
    return Capabilities(placed, profile).select()
}

private fun requireC(type: KType, at: SourceSpan, parameter: Boolean = false) {
    if (type is RefType && type.kind == RefKind.SELF_HOST && parameter) {
        if (type.value == Scalar.UNIT) throw CompilationError(Diagnostic(Stage.IR, "empty pointer target", at))
        return requireC(type.value, at)
    }
    val message = when (type) {
        is RecordType -> when {
            type.enumeration -> "enum $type has no C ABI, pass an explicit integer"
            type.cLayout -> return
            else -> "C boundary needs a value with @CStruct layout, found $type"
        }
        is Scalar -> if (type != Scalar.NEVER) return else "unsupported C signature returning Nothing"
        else -> "managed type $type cannot cross the C boundary"
    }
    throw CompilationError(Diagnostic(Stage.IR, message, at))
}
