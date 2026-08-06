package com.xmlcalabash.datamodel

import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.namespace.Ns
import com.xmlcalabash.namespace.NsP
import net.sf.saxon.ma.arrays.ArrayItemType
import net.sf.saxon.ma.map.MapType
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.XdmAtomicValue

open class WithOptionInstruction(parent: XProcInstruction, name: QName, stepConfig: InstructionConfiguration): VariableBindingContainer(parent, name, stepConfig, NsP.withOption) {
    internal var optionValues: List<XdmAtomicValue> = emptyList()
    internal var initializer: String? = null
    internal var fromShortcut = false

    override fun elaborateInstructions() {
        if (select == null) {
            throw stepConfig.exception(XProcError.xsMissingRequiredAttribute(Ns.select))
        } else {
            asType = asType ?: stepConfig.typeUtils.parseSequenceType("item()*")

            when (select) {
                is XProcShortcutExpression -> {
                    val shortcut = select as XProcShortcutExpression
                    // This is a hack. When parsing an XProc grammar, we don't know the types of the options.
                    // An option shortcut is an AVT, *unless* the underlying type is a map or array.
                    // Now we know the underlying type...
                    val primaryType = asType!!.underlyingSequenceType.primaryType
                    if (primaryType is MapType || primaryType is ArrayItemType) {
                        val expr = XProcExpression.optionInitializer(shortcut.stepConfig, name, shortcut.shortcut, asType!!, shortcut.collection, optionValues)
                        _select = expr.cast(name, asType!!, optionValues)
                    } else {
                        val avt = XProcExpression.optionAvt(shortcut.stepConfig, name, shortcut.shortcut, asType!!, optionValues)
                        _select = avt.cast(name, asType!!, optionValues)
                    }
                }
                is XProcMatchExpression -> {
                    // nop
                }
                else -> {
                    _select = _select!!.cast(name, asType!!, optionValues)
                }
            }
        }

        super.elaborateInstructions()
    }
}