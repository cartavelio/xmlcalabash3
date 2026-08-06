package com.xmlcalabash.datamodel

import com.xmlcalabash.config.StepConfiguration
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.exceptions.XProcException
import com.xmlcalabash.namespace.NsErr
import com.xmlcalabash.util.XProcCollectionFinder
import com.xmlcalabash.util.XProcRoleDiagnostic
import net.sf.saxon.expr.parser.RoleDiagnostic
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.SaxonApiException
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.s9api.XdmAtomicValue
import net.sf.saxon.s9api.XdmValue
import net.sf.saxon.type.BuiltInAtomicType
import java.util.function.Supplier

class XProcSelectExpression private constructor(stepConfig: StepConfiguration, val select: String, asType: SequenceType, collection: Boolean, values: List<XdmAtomicValue>): XProcExpression(stepConfig, asType, collection, values) {
    companion object {
        fun newInstance(stepConfig: StepConfiguration, select: String, asType: SequenceType, collection: Boolean, values: List<XdmAtomicValue> = emptyList()): XProcSelectExpression {
            return XProcSelectExpression(stepConfig, select, asType, collection, values)
        }
    }

    internal var shownSyntaxWarning = false
    internal var requiresValue = false

    override fun cast(name: QName, asType: SequenceType, values: List<XdmAtomicValue>): XProcExpression {
        return optionInitializer(stepConfig, name, select, asType, collection, values, !shownSyntaxWarning)
    }

    override fun xevaluate(runtimeConfig: StepConfiguration): () -> XdmValue {
        return { evaluate(runtimeConfig) }
    }

    override fun evaluate(runtimeConfig: StepConfiguration): XdmValue {
        val compiler = runtimeConfig.newXPathCompiler()

        // Hack
        val uri = stepConfig.baseUri // stepConfig, not runtimeConfig!
        if (uri != null && !uri.toString().startsWith("?uniqueid")) {
            compiler.baseURI = uri
        }

        for ((prefix, uri) in stepConfig.inscopeNamespaces) { // stepConfig!
            compiler.declareNamespace(prefix, uri.toString())
        }
        for (name in variableRefs) {
            compiler.declareVariable(name)
        }
        val selector = try {
            compiler.compile(select).load()
        } catch (ex: SaxonApiException) {
            // This is a bit of a hack; the problem appears in a test case for p:set-attributes but
            // I suppose it's possible that it could occur elsewhere...still, hopefully the message
            // is clear enough.
            if (ex.message != null && ex.message!!.contains("cannot be used as a namespace URI")) {
                throw runtimeConfig.exception(XProcError.xcCannotSetNamespaces())
            }
            throw ex
        }

        val sconfig = runtimeConfig.saxonConfig.configuration
        val defaultCollectionUri = sconfig.defaultCollection
        val collectionFinder = XProcCollectionFinder(defaultCollection, selector.underlyingXPathContext.collectionFinder)
        selector.underlyingXPathContext.collectionFinder = collectionFinder
        selector.resourceResolver = runtimeConfig.documentManager
        sconfig.defaultCollection = XProcCollectionFinder.DEFAULT

        for (name in variableRefs) {
            if (name in staticVariableBindings) {
                selector.setVariable(name, staticVariableBindings[name]!!.evaluate(runtimeConfig))
            } else if (name in variableBindings) {
                selector.setVariable(name, variableBindings[name]!!)
            }
        }

        setupExecutionContext(runtimeConfig, selector)

        var result = try {
            selector.evaluate()
        } catch (ex: XProcException) {
            ex.error.updateAt(stepConfig.location)
            throw ex
        } catch (ex: Throwable) {
            throw ex
        } finally {
            selector.underlyingXPathContext.collectionFinder = collectionFinder.chain
            sconfig.defaultCollection = defaultCollectionUri
            teardownExecutionContext()
        }

        if (asType !== SequenceType.ANY || values.isNotEmpty()) {
            result = patchUriValue(this.stepConfig, result)

            try {
                return runtimeConfig.typeUtils.checkType(result, asType, values, roleSupplier!!)
            } catch (ex: XProcException) {
                if (ex.error.code == NsErr.xd(36) && asType.underlyingSequenceType.primaryType == BuiltInAtomicType.QNAME) {
                    throw ex.error.with(NsErr.xd(61)).exception()
                }
                throw ex
            }
        }

        //println("${select} = ${result}")

        return result
    }

    override fun toString(): String {
        return select
    }
}