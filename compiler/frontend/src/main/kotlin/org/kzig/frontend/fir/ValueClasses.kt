@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package org.kzig.frontend.fir

import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.pipeline.ConfigurationPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.PipelinePhase
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.declarations.FirDeclarationStatus
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.extensions.*
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol

/** Capture source-level value semantics before the JVM-specific value class checkers. */
internal class RegisterSemantics(
    private val values: MutableSet<String>,
) : PipelinePhase<ConfigurationPipelineArtifact, ConfigurationPipelineArtifact>("KZigSemantics") {
    override fun executePhase(input: ConfigurationPipelineArtifact): ConfigurationPipelineArtifact {
        val extensions = input.configuration.extensionsStorage
        val registrar = KZigRegistrar(values)
        if (extensions != null) {
            registrar.register(extensions)
        } else {
            input.configuration.add(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS, registrar)
        }
        return input
    }
}

private class KZigRegistrar(private val values: MutableSet<String>) : CompilerPluginRegistrar() {
    override val pluginId = "org.kzig.frontend"
    override val supportsK2 = true
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) = register(this)
    fun register(storage: ExtensionStorage) = with(storage) {
        FirExtensionRegistrar.registerExtension(object : FirExtensionRegistrar() {
            override fun ExtensionRegistrarContext.configurePlugin() {
                +{ session: FirSession -> ValueClasses(session, values) }
                +::RefMembers
            }
        })
    }
}

private class ValueClasses(session: FirSession, private val values: MutableSet<String>) :
    FirStatusTransformerExtension(session) {
    override fun needTransformStatus(declaration: FirDeclaration): Boolean =
        declaration is FirRegularClass && declaration.status.isValue

    override fun transformStatus(
        status: FirDeclarationStatus,
        regularClass: FirRegularClass,
        containingClass: FirClassLikeSymbol<*>?,
        isLocal: Boolean,
    ): FirDeclarationStatus {
        values.add(regularClass.symbol.classId.asSingleFqName().asString())
        return status.transform {
            isValue = false
            isInline = false
        }
    }
}
