@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)

package org.kzig.frontend.fir

import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.kzig.core.*

/** Once FIR2IR folds constants, a later pass cannot recover which module
 * declared them. Check the resolved property symbols while they still exist. */
internal fun checkConstants(
    files: List<FirFile>,
    inputs: Map<String, SourceInput>,
    dependencies: Map<String, Set<String>>,
    diagnostics: MutableList<Diagnostic>,
) {
    val constants = mutableMapOf<FirBasedSymbol<*>, Pair<FirProperty, SourceInput>>()
    for (file in files) {
        val source = inputs.getValue(file.sourceFile!!.path!!)
        if (source.module == "<builtins>") continue
        for (property in file.declarations.filterIsInstance<FirProperty>()) {
            if (property.status.isConst) constants[property.symbol] = property to source
        }
    }
    if (constants.isEmpty()) return
    for (file in files) {
        val from = inputs.getValue(file.sourceFile!!.path!!)
        file.accept(object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) = element.acceptChildren(this)
            override fun visitResolvedNamedReference(resolvedNamedReference: FirResolvedNamedReference) {
                val (property, owner) = constants[resolvedNamedReference.resolvedSymbol] ?: return
                if (owner.module == from.module) return
                val access = resolvedNamedReference.source ?: return
                val reason = when {
                    owner.module !in dependencies[from.module].orEmpty() -> "missing source dependency"
                    property.status.visibility != Visibilities.Public -> "cannot access ${property.status.visibility} constant"
                    else -> return
                }
                diagnostics += Diagnostic(
                    Stage.FIR, "$reason '${property.name}' in module '${owner.module}' from '${from.module}'",
                    from.span(access.startOffset, access.endOffset),
                    related = listOfNotNull(property.source?.let { owner.span(it.startOffset, it.endOffset) }),
                )
            }
        })
    }
}
