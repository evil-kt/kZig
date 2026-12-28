@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.kzig.ir.*

private const val TASK = "kzig.experimental.task"
private const val YIELD = "kzig.experimental.yieldNow"

private fun IrStatement.symbolName() = (this as? IrCall)?.symbol?.owner?.fqNameWhenAvailable?.asString()

internal fun IrVariable.isTask() = initializer?.symbolName() == TASK

internal fun Body.startTask(variable: IrVariable): Statement {
    if (inTask || variable.isVar) source.fail(variable, "a task needs a local val outside another task")
    val call = variable.initializer as IrCall
    val lambda = call.arguments.singleOrNull().lambdaFunction() ?: source.fail(variable, "expected a suspend lambda")
    val statements = (lambda.body as? IrBlockBody)?.statements ?: source.fail(lambda, "missing task body")
    val end = statements.lastOrNull() as? IrReturn ?: source.fail(lambda, "task needs a final Int expression")
    if (end.returnTargetSymbol != lambda.symbol) source.fail(end, "non-local task result")
    val existing = slots.values.toSet()
    val phases = mutableListOf(mutableListOf<Statement>())
    val outerTry = (end.value as? IrTry)?.takeIf { statements.size == 1 && it.catches.isEmpty() }
    val code = if (outerTry != null) {
        val block = outerTry.tryResult as? IrBlock ?: source.fail(outerTry, "expected a task try block")
        block.statements
    } else statements.dropLast(1) + end.value
    val result = code.lastOrNull() as? IrExpression ?: source.fail(end, "task needs a final Int expression")
    inTask = true
    val plan = try {
        for (step in code.dropLast(1)) {
            if (step.symbolName() == YIELD) phases.add(mutableListOf())
            else phases.last().addAll(statement(step))
        }
        val answer = expression(result)
        val cleanup = outerTry?.finallyExpression?.let(::statement).orEmpty()
        TaskPlan(
            unique(variable.name.asString(), names),
            "kzt_state_${original.symbol}_${tasks.size}", source.at(variable), existing,
            phases, answer, cleanup,
        )
    } finally {
        inTask = false
    }
    tasks[variable.symbol] = plan
    allocates = true
    mayFail = true
    return StartTask(plan)
}

internal fun Body.taskCall(node: IrCall, name: String): Expression {
    if (name == YIELD) source.fail(node, "yieldNow must be a top-level statement of a local task")
    if (name == TASK) source.fail(node, "bind task { ... } to a local val")
    if (inTask) source.fail(node, "nested task control is not supported")
    val receiver = node.arguments.firstOrNull() as? IrGetValue
    val plan = tasks[receiver?.symbol] ?: source.fail(node, "expected a local task handle")
    val operation = TaskOp.entries.find { it.name == name.substringAfterLast('.').uppercase() }
        ?: source.fail(node, "unsupported task operation")
    mayFail = true
    return StepTask(plan, operation, source.at(node))
}
