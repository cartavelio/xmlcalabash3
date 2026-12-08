package com.xmlcalabash.datamodel

import com.xmlcalabash.config.StepConfiguration
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.parsers.XPathExpressionDetails
import com.xmlcalabash.parsers.xpath31.XPathExpressionParser
import com.xmlcalabash.util.UriUtils
import com.xmlcalabash.util.ValueTemplate
import com.xmlcalabash.util.ValueTemplateParser
import com.xmlcalabash.util.XProcRoleDiagnostic
import net.sf.saxon.expr.parser.RoleDiagnostic
import net.sf.saxon.s9api.*
import java.util.function.Supplier

abstract class XProcExpression(val stepConfig: StepConfiguration, val asType: SequenceType, val collection: Boolean, val values: List<XdmAtomicValue>) {
    companion object {
        fun optionInitializer(stepConfig: StepConfiguration,
                                name: QName,
                                select: String,
                                asType: SequenceType = SequenceType.ANY,
                                collection: Boolean = false,
                                values: List<XdmAtomicValue> = emptyList(),
                                syntaxWarning: Boolean = true): XProcSelectExpression {
            val expr = select(stepConfig, select, asType, collection, values, syntaxWarning)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.OPTION, name.eqName, 0)
            }
            return expr
        }

        fun variableInitializer(stepConfig: StepConfiguration,
                                name: QName,
                                select: String,
                                asType: SequenceType = SequenceType.ANY,
                                collection: Boolean = false,
                                values: List<XdmAtomicValue> = emptyList(),
                                syntaxWarning: Boolean = true): XProcSelectExpression {
            val expr = select(stepConfig, select, asType, collection, values, syntaxWarning)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.VARIABLE, name.eqName, 0)
            }
            return expr
        }

        fun whenExpression(stepConfig: StepConfiguration,
                           select: String,
                           asType: SequenceType = SequenceType.ANY,
                           collection: Boolean = false,
                           values: List<XdmAtomicValue> = emptyList(),
                           syntaxWarning: Boolean = true): XProcSelectExpression {
            val expr = select(stepConfig, select, asType, collection, values, syntaxWarning)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.WHEN, "", 0)
            }
            return expr
        }

        fun avtExpression(stepConfig: StepConfiguration,
                          select: String,
                          asType: SequenceType = SequenceType.ANY,
                          collection: Boolean = false,
                          values: List<XdmAtomicValue> = emptyList(),
                          syntaxWarning: Boolean = true): XProcSelectExpression {
            val expr = select(stepConfig, select, asType, collection, values, syntaxWarning)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.VALUE_TEMPLATE, "", 0)
            }
            return expr
        }

        private fun select(stepConfig: StepConfiguration,
                   select: String,
                   asType: SequenceType = SequenceType.ANY,
                   collection: Boolean = false,
                   values: List<XdmAtomicValue> = emptyList(),
                   syntaxWarning: Boolean = true): XProcSelectExpression {
            val expr = XProcSelectExpression.newInstance(stepConfig, select, asType, collection, values)
            expr._details = XPathExpressionParser(stepConfig).parse(select)
            if (expr.details.error != null && syntaxWarning) {
                stepConfig.warn { "Invalid select expression: ${select}: ${expr.details.error?.message ?: "(no explanation)"}" }
                expr.shownSyntaxWarning = true
                //throw stepConfig.exception(XProcError.xsXPathStaticError(expr.details.error?.message ?: ""), expr.details.error!!)
            }
            return expr
        }

        fun optionAvt(stepConfig: StepConfiguration, name: QName, avt: String, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcAvtExpression {
            val expr = avt(stepConfig, avt, asType, values)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.OPTION, name.eqName, 0)
            }
            return expr
        }

        private fun avt(stepConfig: StepConfiguration, avt: String, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcAvtExpression {
            return avt(stepConfig, ValueTemplateParser.parse(stepConfig, avt), asType, values)
        }

        fun optionShortcut(stepConfig: StepConfiguration, name: QName, shortcut: String, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcShortcutExpression {
            val expr = shortcut(stepConfig, shortcut, asType, values)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.OPTION, name.eqName, 0)
            }
            return expr
        }

        private fun shortcut(stepConfig: StepConfiguration, shortcut: String, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcShortcutExpression {
            return XProcShortcutExpression.newInstance(stepConfig, shortcut, asType, values)
        }

        fun match(stepConfig: StepConfiguration, match: String): XProcMatchExpression {
            val expr = XProcMatchExpression.newInstance(stepConfig, match)
            expr._details = XPathExpressionParser(stepConfig).parse(match)
            if (expr.details.error != null) {
                stepConfig.warn { "Invalid match expression: ${match}: ${expr.details.error?.message ?: "(no explanation)"}" }
                //throw stepConfig.exception(XProcError.xsXPathStaticError(expr.details.error?.message ?: ""), expr.details.error!!)
            }
            if (stepConfig is InstructionConfiguration) {
                for ((name, value) in stepConfig.inscopeVariables) {
                    if (value.canBeResolvedStatically()) {
                        expr.setBinding(name, value.select!!.evaluate(stepConfig))
                    }
                }
            }
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.MATCH, "", 0)
            }
            return expr
        }

        internal fun avt(stepConfig: StepConfiguration, avt: ValueTemplate, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcAvtExpression {
            val expr = XProcAvtExpression.newInstance(stepConfig, avt, asType, values)

            val parser = XPathExpressionParser(stepConfig)
            var error: Exception? = null
            var context = false
            var alwaysDynamic = false
            val variables = mutableSetOf<QName>()
            val functions = mutableSetOf<Pair<QName,Int>>()
            for (avtExpr in avt.expressions()) {
                val details = parser.parse(avtExpr)
                if (error == null && details.error != null) {
                    val s = "Invalid value template expression: ${avtExpr}: ${details.error.message ?: "(no explanation)"}"
                    stepConfig.warn { "Invalid value template expression: ${avtExpr}: ${details.error.message ?: "(no explanation)"}" }
                }
                error = error ?: details.error
                context = context || details.contextRef
                alwaysDynamic = alwaysDynamic || details.alwaysDynamic
                variables.addAll(details.variableRefs)
                functions.addAll(details.functionRefs)
            }

            expr._details = XPathExpressionDetails(error, variables, functions, context, alwaysDynamic)
            return expr
        }

        fun optionConstantInitializer(stepConfig: StepConfiguration, name: QName, value: XdmValue, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcConstantExpression {
            val expr = constant(stepConfig, value, asType, values)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.OPTION, name.eqName, 0)
            }
            return expr
        }

        fun variableConstantInitializer(stepConfig: StepConfiguration, name: QName, value: XdmValue, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcConstantExpression {
            val expr = constant(stepConfig, value, asType, values)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.OPTION, name.eqName, 0)
            }
            return expr
        }

        fun whenConstantExpression(stepConfig: StepConfiguration, value: XdmValue, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcConstantExpression {
            val expr = constant(stepConfig, value, asType, values)
            expr.roleSupplier = Supplier {
                XProcRoleDiagnostic(XProcRoleDiagnostic.WHEN, "", 0)
            }
            return expr
        }

        private fun constant(stepConfig: StepConfiguration, value: XdmValue, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcConstantExpression {
            val expr = XProcConstantExpression.newInstance(stepConfig, value, asType, values)
            expr._details = XPathExpressionDetails(error = null, variableRefs = emptySet(), functionRefs = emptySet(), contextRef = false, alwaysDynamic = false)
            return expr
        }

        fun error(stepConfig: StepConfiguration): XProcErrorExpression {
            return XProcErrorExpression.newInstance(stepConfig)
        }
    }

    protected var roleSupplier: Supplier<RoleDiagnostic>? = null

    protected lateinit var _details: XPathExpressionDetails
    val details: XPathExpressionDetails
        get() = _details

    protected val staticVariableBindings = mutableMapOf<QName, XProcExpression>()
    protected val variableBindings = mutableMapOf<QName, XdmValue>()

    private var _contextItem: Any? = null
    var contextItem: Any?
        get() = _contextItem
        set(value) {
            if (value == null || value is XdmValue || value is XProcDocument) {
                _contextItem = value
            } else {
                throw stepConfig.exception(XProcError.xiImpossible("Context item must be a value or a document"))
            }
        }

    private var _defaultCollection = mutableListOf<XProcDocument>()
    val defaultCollection: List<XProcDocument>
        get() = _defaultCollection

    val variableRefs: Set<QName>
        get() = details.variableRefs

    val functionRefs: Set<Pair<QName,Int>>
        get() = details.functionRefs

    val contextRef: Boolean
        get() = details.contextRef

    val alwaysDynamic: Boolean
        get() = details.alwaysDynamic

    fun canBeResolvedStatically(includeContextRef: Boolean = true): Boolean {
        if (details.error != null || details.alwaysDynamic || (includeContextRef && details.contextRef)) {
            return false
        }

        for (name in details.variableRefs) {
            // Why is this needed here? I assume this is going to go away in the refactor for #115
            if (stepConfig is InstructionConfiguration) {
                for ((name, value) in stepConfig.inscopeVariables) {
                    if (value is OptionInstruction && value.static) {
                        staticVariableBindings[name] = value.select!!
                    }
                }
            }

            if (!staticVariableBindings.contains(name)) {
                return false
            }
        }

        return true
    }

    protected var checkedStatic = false
    internal var _staticValue: XdmValue? = null
    val staticValue: XdmValue?
        get() = _staticValue

    abstract fun xevaluate(runtimeConfig: StepConfiguration): () -> XdmValue
    abstract fun evaluate(runtimeConfig: StepConfiguration): XdmValue
    abstract fun cast(name: QName, asType: SequenceType, values: List<XdmAtomicValue> = emptyList()): XProcExpression

    internal open fun computeStaticValue(stepConfig: InstructionConfiguration, alwaysTry: Boolean): XdmValue? {
        if (checkedStatic) {
            return staticValue
        }
        checkedStatic = true

        for (name in variableRefs) {
            val variable = stepConfig.inscopeVariables[name]
            if (variable == null) {
                throw stepConfig.exception(XProcError.xsXPathStaticError(name))
            } else {
                if (variable.canBeResolvedStatically()) {
                    setStaticBinding(name, variable.select!!)
                }
            }
        }

        // The expression can be resolved statically if it doesn't refer to a collection,
        // doesn't have any bindings, and can be resolved statically.
        if (alwaysTry || canBeResolvedStatically()) {
            try {
                _staticValue = evaluate(stepConfig)
            } catch (ex: SaxonApiException) {
                throw stepConfig.exception(XProcError.xsXPathStaticError(ex.message!!))
            }
        }

        return staticValue
    }

    internal fun promoteToStep(step: XProcInstruction, bindingName: QName, inputContext: List<PortBindingContainer>? = null, explicitBinding: Boolean): List<AtomicStepInstruction> {
        val newSteps = mutableListOf<AtomicStepInstruction>()

        val exprStep = AtomicExpressionStepInstruction(step, bindingName, this)
        for (name in variableRefs) {
            val variable = step.inscopeVariables[name]

            if (variable == null) {
                throw stepConfig.exception(XProcError.xsXPathStaticError(name))
            }

            if (variable.canBeResolvedStatically()) {
                exprStep._staticOptions[name] = StaticOptionDetails(stepConfig, variable.name, variable.asType!!, emptyList(), variable.select!!)
            } else {
                val wi = exprStep.withInput()
                wi._port = "Q{${name.namespaceUri}}${name.localName}"
                wi.sequence = true
                val pipe = wi.pipe()
                pipe.setReadablePort(variable.exprStep!!.primaryOutput()!!, false)
            }
        }

        if ((contextRef || explicitBinding) && (inputContext == null || inputContext.isNotEmpty())) {
            val wi = exprStep.withInput()
            wi.port = "source"
            if (inputContext == null) {
                val pipe = wi.pipe()
                pipe.setReadablePort(step.stepConfig.drp!!, true)
            } else {
                for (esource in inputContext) {
                    val pipe = wi.pipe()
                    pipe.setReadablePort(esource, false)
                }
            }
        }

        exprStep.elaborateAtomicStep()

        newSteps.add(exprStep)
        return newSteps
    }

    // The graph owns the expression definition. A delayed result must own a
    // separate evaluation, so resetting/reusing a step cannot change its context.
    internal fun copyForEvaluation(): XProcExpression {
        val copy = when (this) {
            is XProcSelectExpression -> XProcSelectExpression.newInstance(stepConfig, select, asType, collection, values)
            is XProcAvtExpression -> XProcAvtExpression.newInstance(stepConfig, avt, asType, values)
            is XProcMatchExpression -> XProcMatchExpression.newInstance(stepConfig, match)
            is XProcConstantExpression -> XProcConstantExpression.newInstance(stepConfig, staticValue!!, asType, values)
            is XProcErrorExpression -> XProcErrorExpression.newInstance(stepConfig)
            else -> throw UnsupportedOperationException("Cannot copy expression: ${javaClass.name}")
        }
        copy._details = _details
        copy.roleSupplier = roleSupplier
        copy.staticVariableBindings.putAll(staticVariableBindings)
        copy.checkedStatic = checkedStatic
        copy._staticValue = _staticValue
        return copy
    }

    fun reset() {
        variableBindings.clear()
        contextItem = null
        _defaultCollection.clear()
    }

    fun defaultCollection(items: List<XProcDocument>) {
        _defaultCollection.clear()
        _defaultCollection.addAll(items)
    }

    fun setBinding(name: QName, value: XdmValue) {
        if (variableRefs.contains(name)) {
            variableBindings[name] = value
        }
    }

    fun setStaticBinding(name: QName, value: XProcExpression) {
        if (variableRefs.contains(name)) {
            staticVariableBindings[name] = value
        }
    }

    protected fun patchUriValue(config: StepConfiguration, value: XdmValue): XdmValue {
        return UriUtils.patchUriValue(config, value, asType)
    }

    protected fun setupExecutionContext(stepConfig: StepConfiguration, selector: XPathSelector) {
        // If this is being called during compilation, there won't be a thread-local one yet
        stepConfig.saxonConfig.newExecutionContext(stepConfig)

        for (name in variableRefs) {
            val value = if (name in variableBindings) {
                variableBindings[name]!!
            } else {
                staticVariableBindings[name]?.evaluate(stepConfig)
            }
            if (value != null) {
                selector.setVariable(name, value)
            }
        }

        when (contextItem) {
            null -> Unit
            is XdmItem -> {
                selector.contextItem = contextItem as XdmItem
            }
            is XProcDocument -> {
                val doc = contextItem as XProcDocument
                val value = doc.value

                if (value is XdmItem) {
                    selector.contextItem = value
                }
                stepConfig.saxonConfig.addProperties(doc)
            }
        }
    }

    protected fun teardownExecutionContext() {
        if (contextItem is XProcDocument && (contextItem as XProcDocument).value is XdmItem) {
            stepConfig.saxonConfig.removeProperties((contextItem as XProcDocument))
        }

        /*
        for ((_, doc) in variableBindings) {
            if (doc is XProcDocument) {
                stepConfig.saxonConfig.removeProperties(doc)
            }
        }
         */

        stepConfig.saxonConfig.releaseExecutionContext()
    }
}
