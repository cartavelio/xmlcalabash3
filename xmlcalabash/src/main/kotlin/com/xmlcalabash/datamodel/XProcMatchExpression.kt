package com.xmlcalabash.datamodel

import com.xmlcalabash.config.StepConfiguration
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.s9api.XdmAtomicValue
import net.sf.saxon.s9api.XdmMap
import net.sf.saxon.s9api.XdmValue

class XProcMatchExpression private constructor(stepConfig: StepConfiguration, val match: String): XProcExpression(stepConfig, SequenceType.ANY, false, emptyList()) {
    companion object {
        fun newInstance(stepConfig: StepConfiguration, match: String): XProcMatchExpression {
            return XProcMatchExpression(stepConfig, match)
        }
    }

    override fun cast(name: QName, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression {
        throw UnsupportedOperationException("XProcMatchExpression cannot be cast")
    }

    override fun xevaluate(runtimeConfig: StepConfiguration): () -> XdmValue {
        return { evaluate(runtimeConfig) }
    }

    override fun evaluate(runtimeConfig: StepConfiguration): XdmValue {
        var map = XdmMap()
        map = map.put(XdmAtomicValue("match"), XdmAtomicValue(match))
        for ((name, value) in variableBindings) {
            map = map.put(XdmAtomicValue(name), value)
        }
        return map
    }

    override fun toString(): String {
        return match
    }
}