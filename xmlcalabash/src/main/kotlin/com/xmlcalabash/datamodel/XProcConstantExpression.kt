package com.xmlcalabash.datamodel

import com.xmlcalabash.config.StepConfiguration
import net.sf.saxon.ma.arrays.ArrayItem
import net.sf.saxon.ma.map.MapItem
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.s9api.XdmAtomicValue
import net.sf.saxon.s9api.XdmValue

class XProcConstantExpression private constructor(stepConfig: StepConfiguration, value: XdmValue, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression(stepConfig, asType, false, values) {
    companion object {
        fun newInstance(stepConfig: StepConfiguration, value: XdmValue, asType: SequenceType = SequenceType.ANY, values: List<XdmAtomicValue> = emptyList()): XProcConstantExpression {
            return XProcConstantExpression(stepConfig, value, asType, values)
        }
    }

    init {
        _staticValue = patchUriValue(stepConfig, value)
    }

    override fun cast(name: QName, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression {
        return optionConstantInitializer(stepConfig, name, staticValue!!, asType, values)
    }

    override fun xevaluate(runtimeConfig: StepConfiguration): () -> XdmValue {
        return { staticValue!! }
    }

    override fun evaluate(runtimeConfig: StepConfiguration): XdmValue {
        return runtimeConfig.typeUtils.checkType(staticValue!!, asType, values, roleSupplier!!)
    }

    override fun computeStaticValue(stepConfig: InstructionConfiguration, alwaysTry: Boolean): XdmValue {
        checkedStatic = true
        return staticValue!!
    }

    override fun toString(): String {
        val value = _staticValue!!.underlyingValue
        when (value) {
            is MapItem -> {
                val size = value.size()
                if (size > 0) {
                    return "...map with ${size} keys..."
                }
                return "...empty map..."
            }
            is ArrayItem -> {
                val size = value.length
                if (size > 0) {
                    return "...array with ${size} items..."
                }
                return "...empty array..."
            }
            else -> return value.stringValue
        }
    }
}