@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class,
    org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi::class)

package org.kzig.frontend.fir

import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.KtRealSourceElementKind
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.extensions.*
import org.jetbrains.kotlin.fir.plugin.createConeType
import org.jetbrains.kotlin.fir.plugin.createTopLevelProperty
import org.jetbrains.kotlin.fir.plugin.createTopLevelFunction
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.name.*

private object RefMemberKey : GeneratedDeclarationKey()

/** Expose fields as extension properties during K2 member lookup. Actual Ref
 * members still take precedence. The IR stage supplies the read/write operation. */
internal class RefMembers(session: FirSession) : FirDeclarationGenerationExtension(session) {
    private val packages by lazy {
        val provider = session.firProvider
        provider.symbolProvider.symbolNamesProvider.getPackageNames().orEmpty().map(::FqName)
            .filter { provider.getFirFilesByPackage(it).isNotEmpty() && it != FqName("kzig") }
    }

    private val records by lazy {
        val files = packages.flatMap { session.firProvider.getFirFilesByPackage(it) }
        files.flatMap { it.declarations }.filterIsInstance<FirRegularClass>().filter {
            it.classKind == ClassKind.CLASS && it.typeParameters.isEmpty()
        }
    }

    private val fields by lazy {
        records.flatMap { klass ->
            klass.declarations.filterIsInstance<FirProperty>().filter {
                it.name.asString() != "value" && !Visibilities.isPrivate(it.status.visibility)
            }
                .map { klass to it }
        }.groupBy { it.second.name }
    }

    private val methods by lazy {
        records.flatMap { klass ->
            klass.declarations.filterIsInstance<FirNamedFunction>().filter {
                it.source?.kind == KtRealSourceElementKind &&
                    it.name.asString() !in setOf("equals", "hashCode", "toString", "copy", "access", "readOnly") &&
                    !it.name.asString().startsWith("component") && !Visibilities.isPrivate(it.status.visibility) &&
                    it.typeParameters.isEmpty() && it.receiverParameter == null
            }.map { klass to it }
        }.groupBy { it.second.name }
    }

    override fun getTopLevelCallableIds(): Set<CallableId> =
        packages.flatMapTo(mutableSetOf()) { pkg -> (fields.keys + methods.keys).map { CallableId(pkg, it) } }

    override fun generateFunctions(callableId: CallableId, context: MemberGenerationContext?): List<FirNamedFunctionSymbol> {
        if (context != null || callableId.packageName !in packages) return emptyList()
        return methods[callableId.callableName].orEmpty().map { (klass, method) ->
            val target = klass.symbol.classId.createConeType(session)
            val receiver = ClassId.topLevel(FqName("kzig.ReadOnlyRef")).createConeType(session, arrayOf(target))
            createTopLevelFunction(
                RefMemberKey, callableId, method.symbol.resolvedReturnType,
                containingFileName = "KZigRefMembers.kt",
            ) {
                extensionReceiverType(receiver)
                method.valueParameters.forEach { valueParameter(it.name, it.symbol.resolvedReturnType) }
            }.symbol
        }
    }

    override fun generateProperties(callableId: CallableId, context: MemberGenerationContext?): List<FirPropertySymbol> {
        if (context != null || callableId.packageName !in packages) return emptyList()
        return fields[callableId.callableName].orEmpty().flatMap { (klass, property) ->
            val target = klass.symbol.classId.createConeType(session)
            listOf("Ref", "ReadOnlyRef").map { ref ->
                val id = ClassId.topLevel(FqName("kzig.$ref"))
                val receiver = id.createConeType(session, arrayOf(target))
                createTopLevelProperty(
                    RefMemberKey, callableId, property.symbol.resolvedReturnType,
                    isVal = ref == "ReadOnlyRef" || property.isVal, hasBackingField = false,
                    containingFileName = "KZigRefMembers.kt",
                ) {
                    extensionReceiverType(receiver)
                }.symbol
            }
        }
    }
}
