package com.xmlcalabash.config

import com.xmlcalabash.datamodel.DeclareStepInstruction
import com.xmlcalabash.datamodel.DocumentContext
import com.xmlcalabash.namespace.NsCx
import com.xmlcalabash.namespace.NsP
import com.xmlcalabash.util.Report
import com.xmlcalabash.util.TypeUtils
import com.xmlcalabash.util.Verbosity
import net.sf.saxon.s9api.QName
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.s9api.ValidationMode

open class StepConfiguration(val saxonConfig: SaxonConfiguration,
                             val context: DocumentContext,
                             val environment: XProcEnvironment) : XProcEnvironment by environment, DocumentContext by context {
    protected val _inscopeStepTypes = mutableMapOf<QName, DeclareStepInstruction>()
    val inscopeStepTypes: Map<QName, DeclareStepInstruction> = _inscopeStepTypes

    var validationMode = ValidationMode.DEFAULT

    var _qnameMapType: SequenceType? = null
    val qnameMapType: SequenceType
        get() {
            if (_qnameMapType == null) {
                _qnameMapType = typeUtils.parseXsSequenceType("map(xs:QName,item()*)")
            }
            return _qnameMapType!!
        }

    private var _stepType: QName? = null
    var stepType: QName?
        get() = _stepType
        internal set(value) {
            _stepType = value
        }

    private var _stepName: String? = null
    var stepName: String
        get() {
            if (_stepName == null) {
                return ""
            }
            return _stepName!!
        }
        set(value) {
            _stepName = value
        }

    private var _typeUtils: TypeUtils? = null
    val typeUtils: TypeUtils
        get() {
            if (_typeUtils == null) {
                _typeUtils = TypeUtils(this)
            }
            return _typeUtils!!
        }

    internal var _version: Double? = null
    val version: Double
        get() = _version ?: 3.1

    override fun copy(): StepConfiguration {
        val newConfig = StepConfiguration(saxonConfig, context.copy(), environment)
        newConfig._inscopeStepTypes.putAll(_inscopeStepTypes)
        newConfig.validationMode = validationMode
        newConfig._stepName = _stepName
        newConfig._version = _version
        return newConfig
    }

    fun error(message: () -> String) {
        environment.messageReporter.report(Verbosity.ERROR) { Report(Verbosity.ERROR, this, message) }
    }

    fun warn(message: () -> String) {
        environment.messageReporter.report(Verbosity.WARN) { Report(Verbosity.WARN, this, message) }
    }

    fun info(message: () -> String) {
        environment.messageReporter.report(Verbosity.INFO) { Report(Verbosity.INFO, this, message) }
    }

    fun debug(message: () -> String) {
        environment.messageReporter.report(Verbosity.DEBUG) { Report(Verbosity.DEBUG, this, message) }
    }

    fun trace(message: () -> String) {
        environment.messageReporter.report(Verbosity.TRACE) { Report(Verbosity.TRACE, this, message) }
    }

    fun putStepType(type: QName, decl: DeclareStepInstruction) {
        _inscopeStepTypes[type] = decl
    }

    fun stepDeclaration(name: QName): DeclareStepInstruction? {
        return inscopeStepTypes[name]
    }

    fun stepAvailable(name: QName): Boolean {
        val decl = stepDeclaration(name)
        if (decl != null) {
            if (decl.isAtomic) {
                return environment.atomicStepAvailable(name)
            }
            return true
        }

        // Special cases...
        return name in listOf(NsP.forEach, NsP.viewport, NsP.choose, NsP.`if`, NsP.group, NsP.`try`,
            NsCx.until, NsCx.`while`,
            NsP.run)
    }

    override fun atomicStepAvailable(type: QName): Boolean {
        val decl = stepDeclaration(type)
        if (decl == null) {
            return environment.atomicStepAvailable(type)
        }
        return decl.isAtomic
    }

}