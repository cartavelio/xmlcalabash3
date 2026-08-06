package com.xmlcalabash.datamodel

import com.xmlcalabash.config.StepConfiguration
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.util.ValueTemplate
import net.sf.saxon.expr.flwor.WindowClause
import net.sf.saxon.expr.parser.RoleDiagnostic
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.s9api.XdmAtomicValue
import net.sf.saxon.s9api.XdmNode
import net.sf.saxon.s9api.XdmValue
import net.sf.saxon.type.BuiltInAtomicType
import net.sf.saxon.type.StringConverter.StringToUntypedAtomic
import java.util.function.Supplier

class XProcAvtExpression private constructor(stepConfig: StepConfiguration, val avt: ValueTemplate, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression(stepConfig, asType, false, values) {
    companion object {
        fun newInstance(stepConfig: StepConfiguration, avt: ValueTemplate, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcAvtExpression {
            return XProcAvtExpression(stepConfig, avt, asType, values)
        }
    }

    override fun cast(name: QName, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression {
        // FIXME: what about name?
        if (details.error == null) {
            return avt(stepConfig, avt, asType, values)
        }
        return this
    }

    override fun xevaluate(runtimeConfig: StepConfiguration): () -> XdmValue {
        return { evaluate(runtimeConfig) }
    }

    override fun evaluate(runtimeConfig: StepConfiguration): XdmValue {
        val sb = StringBuilder()

        for (index in avt.value.indices) {
            if (index % 2 == 0) {
                sb.append(avt.value[index])
            } else {
                val compiler = runtimeConfig.newXPathCompiler()
                for (name in variableRefs) {
                    compiler.declareVariable(name)
                }

                val selector = compiler.compile(avt.value[index]).load()
                //selector.resourceResolver = stepConfiguration.pipelineConfig.documentManager

                setupExecutionContext(runtimeConfig, selector)
                val result = try {
                    for ((name, value) in variableBindings) {
                        selector.setVariable(name, value)
                    }
                    selector.evaluate()
                } finally {
                    teardownExecutionContext()
                }

                // Check that all the parts are ok, but rely on sequence construction from the top
                // level (so that we get the correct separators, for example).
                for (item in result.iterator()) {
                    if (!(item is XdmNode || item is XdmAtomicValue)) {
                        throw stepConfig.exception(XProcError.xdInvalidAvtResult(avt.value[index]))
                    }
                }

                sb.append(result.underlyingValue.stringValue)
            }
        }

        if (asType.underlyingSequenceType.primaryType == BuiltInAtomicType.ANY_URI && runtimeConfig.baseUri != null) {
            val value = patchUriValue(this.stepConfig, XdmAtomicValue(sb.toString()))
            val role: Supplier<RoleDiagnostic> = Supplier {
                    RoleDiagnostic(RoleDiagnostic.TEMPLATE_RESULT, "", 0)
                }
            return runtimeConfig.typeUtils.checkType(value, asType, values, role)
        }

        if (asType !== SequenceType.ANY || values.isNotEmpty()) {
            // This must be an attribute, so treat the value as untyped atomic to begin with
            val value = StringToUntypedAtomic().convert(XdmAtomicValue(sb.toString()).underlyingValue)
            val role: Supplier<RoleDiagnostic> = Supplier {
                RoleDiagnostic(RoleDiagnostic.TEMPLATE_RESULT, "", 0)
            }
            return runtimeConfig.typeUtils.checkType(XdmAtomicValue(value), asType, values, role)
        }

        return XdmAtomicValue(sb.toString())
    }

    override fun toString(): String {
        return avt.toString()
    }
}