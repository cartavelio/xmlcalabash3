package com.xmlcalabash.runtime.steps

import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.runtime.LazyValue
import com.xmlcalabash.runtime.XProcStepConfiguration
import com.xmlcalabash.runtime.model.AtomicBuiltinStepModel
import net.sf.saxon.s9api.QName
import org.apache.logging.log4j.kotlin.logger
import java.time.Duration

class AtomicOptionStep(config: XProcStepConfiguration, atomic: AtomicBuiltinStepModel, val externalName: QName): AtomicStep(config, atomic) {
    private var _externalValue: XProcDocument? = null
    var externalValue: XProcDocument?
        get() = _externalValue
        set(value) {
            _externalValue = value
        }
    internal val atomicOptionValues = mutableMapOf<QName, LazyValue>()
    private var result: XProcDocument? = null

    override val stepTimeout: Duration = Duration.ZERO

    override fun instantiate() {
        // nop
    }

    override fun prepare() {
        for ((name, value) in atomicOptionValues) {
            implementation.option(name, value)
        }
    }

    override fun run() {
        result = null
        try {
            super.run()
        } catch (ex: Throwable) {
            result = null
            throw ex
        } finally {
            atomicOptionValues.clear()
        }
    }

    override fun output(port: String, document: XProcDocument) {
        if (port == "result") {
            result = document
        }
        super.output(port, document)
    }

    internal fun takeResult(): XProcDocument {
        val document = result ?: throw IllegalStateException("Option produced no value")
        result = null
        return document
    }

    override fun runImplementation() {
        if (externalValue == null) {
            logger.debug { "  Compute option value" }
            super.runImplementation()
        } else {
            logger.debug { "  Option value: ${externalValue!!.value}" }
            output("result", externalValue!!)
        }
    }

}
