package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** This stage has no K2 dependency. Its input is owned by a single compilation. */
fun analyze(program: Program, options: CompilerOptions, prepared: FunctionPlanner? = null): Program {
    val grouping = prepared ?: FunctionPlanner(options.defaultCStruct)
    val planner = grouping.layouts
    val records = if (prepared == null) planner.plan(program.records, options.defaultCStruct) else program.records
    val summaries = prepared?.summaries ?: planner.validateArguments(program.genericUses)
    val verified = RepresentationCheck(program.copy(genericSummaries = summaries)).run()
    for (signature in program.functions) {
        if (signature.entry || !signature.linkage.cAbi) continue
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
    val checked = EffectAnalyzer(verified.copy(records = records)).analyze()
    checkTasks(checked)
    Lifetimes(checked).check()
    checkPermissions(checked)
    val profile = options.profile
    val placed = if (profile.optimizeTemporaries && !profile.gcStress) Placement(checked).optimize() else checked
    val selected = Capabilities(placed, profile).select().planProjectedMethods()
    selected.validateNativeEntries()
    return Specializations(selected, grouping).select(options.dumpAnalysis || options.emitIndex)
}

private fun requireC(type: KType, at: SourceSpan, parameter: Boolean = false) {
    if (type is RefType && type.kind == RefKind.SELF_HOST && parameter) {
        if (type.value == Scalar.UNIT) throw CompilationError(Diagnostic(Stage.IR, "empty pointer target", at))
        return requireC(type.value, at)
    }
    val message = when (type) {
        is ZigNative -> if (type.isCPointer) return else "unsupported native type in C ABI: ${type.name}"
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
