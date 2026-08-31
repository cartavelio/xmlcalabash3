package com.xmlcalabash.util

import com.xmlcalabash.datamodel.DocumentContext
import com.xmlcalabash.datamodel.SpecialType
import com.xmlcalabash.datamodel.Visibility
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.exceptions.XProcException
import com.xmlcalabash.io.MediaType
import com.xmlcalabash.namespace.*
import net.sf.saxon.event.ReceiverOption
import net.sf.saxon.expr.parser.RoleDiagnostic
import net.sf.saxon.expr.parser.XPathParser
import net.sf.saxon.ma.arrays.ArrayItem
import net.sf.saxon.ma.map.MapItem
import net.sf.saxon.ma.map.MapType
import net.sf.saxon.om.*
import net.sf.saxon.s9api.*
import net.sf.saxon.s9api.SequenceType
import net.sf.saxon.sxpath.IndependentContext
import net.sf.saxon.trans.XPathException
import net.sf.saxon.type.BuiltInAtomicType
import net.sf.saxon.type.StringConverter
import net.sf.saxon.value.*
import java.net.URI
import java.net.URISyntaxException
import java.util.function.Supplier
import kotlin.Boolean
import kotlin.Exception
import kotlin.IllegalArgumentException
import kotlin.RuntimeException
import kotlin.String
import kotlin.let
import kotlin.text.contains
import kotlin.text.indexOf
import kotlin.text.split
import kotlin.text.startsWith
import kotlin.text.substring
import kotlin.text.toRegex
import kotlin.text.trim

class TypeUtils(val context: DocumentContext) {
    companion object {
        private val parsedXsTypes = mutableMapOf<String, SequenceType>()
        private var vara = QName("a")
        private var varb = QName("b")

        fun sequenceTypeToString(asType: SequenceType): String {
            val baseType = asType.itemType.typeName
            val occur = asType.occurrenceIndicator.toString()
            return "${baseType}${occur}"
        }

        fun asMap(inputMap: XdmMap): Map<QName, XdmValue> {
            val map = mutableMapOf<QName, XdmValue>()
            for (key in inputMap.keySet()) {
                val value = inputMap.get(key)
                val qvalue = key.underlyingValue
                val qkey = if (qvalue is QNameValue) {
                    QName(qvalue.prefix, qvalue.namespaceURI.toString(), qvalue.localName)
                } else {
                    throw RuntimeException("Expected map of QName keys")
                }
                map.put(qkey, value)
            }
            return map
        }

        fun asXdmMap(inputMap: Map<QName, XdmValue>): XdmMap {
            var map = XdmMap()
            for ((key, value) in inputMap) {
                map = map.put(XdmAtomicValue(key), value)
            }
            return map
        }

        fun asXdmMap(inputMap: MapItem): XdmMap {
            var map = XdmMap()
            for (pair in inputMap.keyValuePairs()) {
                var value: XdmValue = XdmEmptySequence.getInstance()
                val key = XdmAtomicValue(pair.key)
                for (index in 0 ..< pair.value.length) {
                    val item = pair.value.itemAt(index)
                    when (item) {
                        is NodeInfo -> value = value.append(XdmNode(item))
                        is GroundedValue -> value = value.append(XdmValue.wrap(item))
                        else -> throw IllegalArgumentException("Unsupported item type in map conversion")
                    }
                }
                map = map.put(key, value)
            }
            return map
        }

        fun asGenericMap(inputMap: XdmMap): Map<XdmAtomicValue, XdmValue> {
            val map = mutableMapOf<XdmAtomicValue, XdmValue>()
            for (key in inputMap.keySet()) {
                val value = inputMap.get(key)
                map[key] = value
            }
            return map
        }

        fun attributeInfo(name: QName, value: String, location: Location? = null): AttributeInfo {
            return AttributeInfo(fqName(name), BuiltInAtomicType.UNTYPED_ATOMIC, value, location, ReceiverOption.NONE)
        }

        fun fqName(name: QName): FingerprintedQName =
            FingerprintedQName(name.prefix, name.namespaceUri, name.localName)
    }

    fun parseBoolean(bool: String): Boolean {
        val value = castAtomicAs(XdmAtomicValue(bool), ItemType.BOOLEAN, mapOf())
        return value.booleanValue
    }

    fun parseQName(name: String): QName {
        return parseQName(name, context.inscopeNamespaces, NamespaceUri.NULL)
    }

    fun parseQName(name: String, context: XdmNode, useDefault: Boolean = false): QName {
        val inscopeNamespaces = mutableMapOf<String, NamespaceUri>()
        var default = NamespaceUri.NULL
        for (ns in context.axisIterator(Axis.NAMESPACE)) {
            val prefix = ns.nodeName?.localName ?: ""
            inscopeNamespaces[prefix] = NamespaceUri.of(ns.stringValue)
            if (prefix == "") {
                default = NamespaceUri.of(ns.stringValue)
            }
        }
        if (useDefault) {
            return parseQName(name, inscopeNamespaces, default)
        }
        return parseQName(name, inscopeNamespaces)
    }

    fun parseQName(name: String, inscopeNamespaces: Map<String, NamespaceUri>): QName {
        return parseQName(name, inscopeNamespaces, NamespaceUri.NULL)
    }

    fun parseQName(name: String, inscopeNamespaces: Map<String, NamespaceUri>, defaultNamespace: NamespaceUri): QName {
        if (name.startsWith("Q{")) {
            val pos = name.indexOf("}")
            if (pos < 0) {
                throw context.exception(XProcError.xdInvalidQName(name))
            }
            return QName(NamespaceUri.of(name.substring(2, pos)), parseNCName(name.substring(pos + 1)))
        }

        val pos = name.indexOf(":")
        if (pos < 0) {
            return QName(defaultNamespace, parseNCName(name))
        }

        val prefix = parseNCName(name.substring(0, pos))
        if (inscopeNamespaces.containsKey(prefix)) {
            parseNCName(name.substring(pos+1)) // check that the local name is an NCName
            return QName(inscopeNamespaces[prefix], name)
        } else {
            throw context.exception(XProcError.xdInvalidPrefix(name, prefix))
        }
    }

    fun parseNCName(name: String): String {
        val value = castAtomicAs(XdmAtomicValue(name), ItemType.NCNAME, mapOf())
        return value.stringValue
    }

    fun stringAttributeMap(attr: Map<String, String?>): AttributeMap {
        var map: AttributeMap = EmptyAttributeMap.getInstance()
        for ((name, value) in attr) {
            if (value != null) {
                map = map.put(attributeInfo(QName(name), value))
            }
        }
        return map
    }

    fun attributeMap(attr: Map<QName, String?>): AttributeMap {
        var map: AttributeMap = EmptyAttributeMap.getInstance()
        for ((name, value) in attr) {
            if (value != null) {
                map = map.put(attributeInfo(name, value))
            }
        }
        return map
    }

    fun attributeMap(attributes: AttributeMap): Map<QName, String?> {
        val map = mutableMapOf<QName, String?>()
        for (attr in attributes) {
            val qname = QName(attr.nodeName.prefix, attr.nodeName.uri, attr.nodeName.localPart)
            map[qname] = attr.value
        }
        return map
    }

    fun asXdmArray(inputArray: ArrayItem): XdmArray {
        var array = XdmArray()
        for (item in inputArray.members()) {
            when (item) {
                is NodeInfo -> array = array.addMember(XdmNode(item))
                is GroundedValue -> array = array.addMember(XdmValue.wrap(item))
                else -> throw IllegalArgumentException("Unsupported item type in array conversion")
            }
        }
        return array
    }

    fun parseXsSequenceType(asExpr: String): SequenceType {
        parsedXsTypes[asExpr]?.let { return it }

        val processor = context.processor
        val config = processor.getUnderlyingConfiguration()
        val icontext = IndependentContext(config)
        icontext.clearAllNamespaces() // We get no defaults
        icontext.declareNamespace("xs", NsXs.namespace)
        icontext.declareNamespace("fn", NsFn.namespace)
        icontext.declareNamespace("map", NsFn.mapNamespace)
        icontext.declareNamespace("array", NsFn.arrayNamespace)
        icontext.declareNamespace("math", NsFn.mathNamespace)
        icontext.declareNamespace("saxon", NamespaceUri.of("http://saxon.sf.net/"))

        icontext.setXPathLanguageLevel(31)
        val parser = XPathParser(icontext)
        val st = parser.parseSequenceType(asExpr, icontext)
        parsedXsTypes[asExpr] = SequenceType.fromUnderlyingSequenceType(processor, st)
        return parsedXsTypes[asExpr]!!
    }

    fun parseSpecialType(type: String): SpecialType {
        when (type) {
            "XPathExpression" -> return SpecialType.XPATH_EXPRESSION
            "XSLTSelectionPattern" -> return SpecialType.XSLT_SELECTION_PATTERN
            "RegularExpression" -> return SpecialType.REGULAR_EXPRESSION
            "EQNameList" -> return SpecialType.EQNAME_LIST
            else -> {
                throw context.exception(XProcError.xiNotASpecialType(type))
            }
        }
    }

    fun parseExcludeInlinePrefixes(prefixes: String): Set<NamespaceUri> {
        if (prefixes.trim() == "") {
            throw context.exception(XProcError.xsInvalidExcludePrefix())
        }

        val uriSet = mutableSetOf<NamespaceUri>()
        uriSet.add(NsP.namespace)
        for (token in prefixes.split("\\s+".toRegex())) {
            when (token) {
                "#all" -> {
                    for ((_, uri) in context.inscopeNamespaces) {
                        uriSet.add(uri)
                    }
                }
                "#default" -> {
                    if (context.inscopeNamespaces[""] == null) {
                        throw context.exception(XProcError.xsNoDefaultNamespace())
                    } else {
                        uriSet.add(context.inscopeNamespaces[""]!!)
                    }
                }
                else -> {
                    val uri = context.inscopeNamespaces[token]
                    if (uri == null) {
                        throw context.exception(XProcError.xsInvalidExcludePrefix(token))
                    } else {
                        uriSet.add(uri)
                    }
                }
            }
        }

        return uriSet
    }

    fun parseValues(text: String): List<XdmAtomicValue> {
        val values = mutableListOf<XdmAtomicValue>()
        val compiler = context.newXPathCompiler()
        val selector = compiler.compile(text).load()
        for (value in selector.evaluate().iterator()) {
            when (value) {
                is XdmAtomicValue -> values.add(value)
                else -> throw context.exception(XProcError.xsInvalidValues(value.toString()))
            }
        }

        return values
    }

    fun parseVisibility(visible: String): Visibility {
        return when (visible) {
            "private" -> Visibility.PRIVATE
            "public" -> Visibility.PUBLIC
            else -> throw context.exception(XProcError.xsValueDoesNotSatisfyType(visible, "Visibility"))
        }
    }

    fun parseContentTypes(text: String): List<MediaType> {
        try {
            val alist = ArrayList<MediaType>()
            for (mt in MediaType.parseList(text)) {
                alist.add(mt)
            }
            return alist
        } catch (ex: XProcException) {
            throw ex.error.asStatic().exception()
        }
    }

    fun parseSequenceType(asExpr: String): SequenceType {
        val config = context.processor.getUnderlyingConfiguration()
        val icontext = IndependentContext(config)
        icontext.clearAllNamespaces() // We get no defaults
        for ((prefix, uri) in context.inscopeNamespaces) {
            icontext.declareNamespace(prefix, uri)
        }

        try {
            icontext.setXPathLanguageLevel(31)
            val parser = XPathParser(icontext)
            val st = parser.parseSequenceType(asExpr, icontext)
            return SequenceType.fromUnderlyingSequenceType(context.processor, st)
        } catch (ex: XPathException) {
            throw context.exception(XProcError.xsInvalidSequenceType(asExpr), ex)
        }
    }

    fun xpathEq(left: XdmValue, right: XdmValue): Boolean {
        return xpathEqual(left, right, "eq")
    }

    fun xpathEqual(left: XdmValue, right: XdmValue): Boolean {
        return xpathEqual(left, right, "=")
    }

    private fun xpathEqual(left: XdmValue, right: XdmValue, op: String): Boolean {
        val compiler = context.newXPathCompiler()
        compiler.declareVariable(vara)
        compiler.declareVariable(varb)
        val exec = compiler.compile("\$a ${op} \$b")
        val selector = exec.load()
        selector.setVariable(vara, left)
        selector.setVariable(varb, right)
        return selector.effectiveBooleanValue()
    }

    fun xpathDeepEqual(left: XdmValue, right: XdmValue): Boolean {
        val compiler = context.newXPathCompiler()
        compiler.declareVariable(vara)
        compiler.declareVariable(varb)
        val exec = compiler.compile("deep-equal(\$a,\$b)")
        val selector = exec.load()
        selector.setVariable(vara, left)
        selector.setVariable(varb, right)
        return selector.effectiveBooleanValue()
    }

    fun parseAsType(value: String, type: SequenceType, roleSupplier: Supplier<RoleDiagnostic>): XdmValue {
        val compiler = context.newXPathCompiler()
        val exec = compiler.compile(value)
        val selector = exec.load()
        val result = selector.evaluate()
        return validateAsType(result, type, roleSupplier)
    }

    fun checkType(value: XdmValue, sequenceType: SequenceType?, values: List<XdmAtomicValue>, roleSupplier: Supplier<RoleDiagnostic>): XdmValue {
        // If we get a node, but we want an atomic type, treat it's string value as untyped atomic...
        var newValue = if (value is XdmNode && sequenceType != null && sequenceType.itemType.underlyingItemType.isAtomicType) {
            XdmAtomicValue(StringConverter.StringToUntypedAtomic().convert(XdmAtomicValue(value.underlyingNode.stringValue).underlyingValue))
        } else {
            value
        }

        if (sequenceType != null) {
            val code = sequenceType.itemType.underlyingItemType.basicAlphaCode

            if (newValue === XdmEmptySequence.getInstance()) {
                if (sequenceType.occurrenceIndicator == OccurrenceIndicator.ZERO
                    || sequenceType.occurrenceIndicator == OccurrenceIndicator.ZERO_OR_ONE
                    || sequenceType.occurrenceIndicator == OccurrenceIndicator.ZERO_OR_MORE) {
                    return value
                }
                throw context.exception(XProcError.xdBadType("Empty sequence not allowed"))
            }

            // We've got a bit of a hack here. If the input is a string, but the type is a
            // map or array, attempt to parse the string. For simple atomic values, like strings
            // or numbers, we don't have to do this
            newValue = if (newValue.underlyingValue is StringValue && (code == "FA" || code == "FM")) {
                parseAsType(newValue.underlyingValue.stringValue, sequenceType, roleSupplier)
            } else {
                validateAsType(newValue, sequenceType, roleSupplier)
            }
        }

        if (values.isNotEmpty()) {
            for (item in newValue) {
                checkType(item, values)
            }
        }

        return newValue
    }

    private fun checkType(value: XdmValue, values: List<XdmAtomicValue>) {
        for (alt in values) {
            if (xpathEq(value, alt)) {
                return
            }
        }
        throw context.exception(XProcError.xdValueNotAllowed(value, values))
    }

    private fun validateAsType(value: XdmValue, type: SequenceType, roleSupplier: Supplier<RoleDiagnostic>): XdmValue {
        if (promoteToQNameMap(value, type)) {
            return promoteMap(value)
        }

        val ptype = type.underlyingSequenceType.primaryType
        if (value is XdmAtomicValue) {
            if (ptype == BuiltInAtomicType.ANY_URI) {
                if (value.primitiveTypeName == NsXs.anyURI) {
                    return value
                }
                if (value.underlyingValue is StringValue) {
                    try {
                        return XdmAtomicValue(URI(value.underlyingValue.stringValue))
                    } catch (ex: URISyntaxException) {
                        throw context.exception(XProcError.xdInvalidUri(value.underlyingValue.stringValue), ex)
                    }
                }
            }
            if (ptype == BuiltInAtomicType.QNAME) {
                if (value.primitiveTypeName == NsXs.QName) {
                    return value
                }
                if (value.underlyingValue is StringValue) {
                    val qname = parseQName(value.underlyingValue.stringValue, context.inscopeNamespaces)
                    return XdmAtomicValue(qname)
                }
            }
        }


        val th = context.processor.underlyingConfiguration.typeHierarchy
        try {
            val result = th.applyFunctionConversionRules(value.underlyingValue,
                type.underlyingSequenceType, roleSupplier, context.location.asSaxonLocation())
            return XdmValue.wrap(result)
        } catch (ex: Exception) {
            throw context.exception(XProcError.xdBadType(value.toString(), type.underlyingSequenceType.primaryType.toExportString()), ex)
        }
    }

    private fun promoteToQNameMap(value: XdmValue, type: SequenceType): Boolean {
        if (type.underlyingSequenceType.primaryType !is MapType) {
            return false
        }

        var promote = false
        for (item in value.iterator()) {
            if (item is XdmMap) {
                val mapType = type.underlyingSequenceType.primaryType as MapType
                if (mapType.keyType == BuiltInAtomicType.QNAME) {
                    for (key in item.keySet()) {
                        if (key.underlyingValue !is StringValue && key.underlyingValue !is QNameValue) {
                            return false
                        }
                    }
                    promote = true
                }
            } else {
                return false
            }
        }

        return promote
    }

    private fun promoteMap(value: XdmValue): XdmValue {
        var newValue: XdmValue = XdmEmptySequence.getInstance()

        for (item in value.iterator()) {
            item as XdmMap
            var newMap: XdmMap = XdmMap()
            for (key in item.keySet()) {
                if (key.underlyingValue is QNameValue) {
                    newMap = newMap.put(key, item.get(key))
                } else {
                    val qkey = parseQName(key.underlyingValue.stringValue, context.inscopeNamespaces)
                    newMap = newMap.put(XdmAtomicValue(qkey), item.get(key))
                }
            }
            if (value.size() == 1) {
                return newMap
            }
            newValue = newValue.append(newMap)
        }

        return newValue
    }

    fun xpathCastAs(value: XdmValue, type: QName): XdmValue {
        if (type.namespaceUri != NsXs.namespace) {
            throw context.exception(XProcError.xiImpossible("Attempt to cast to non-xs type"))
        }

        val compiler = context.newXPathCompiler()
        compiler.declareVariable(vara)
        val exec = compiler.compile("\$a cast as Q{${NsXs.namespace}}${type.localName}")
        val selector = exec.load()
        selector.setVariable(vara, value)
        return selector.evaluate()
    }

    fun xpathTreatAs(value: XdmValue, type: QName): XdmValue {
        if (type.namespaceUri != NsXs.namespace) {
            throw context.exception(XProcError.xiImpossible("Attempt to treat as non-xs type"))
        }

        val compiler = context.newXPathCompiler()
        compiler.declareVariable(vara)
        val exec = compiler.compile("\$a treat as Q{${NsXs.namespace}}${type.localName}")
        val selector = exec.load()
        selector.setVariable(vara, value)
        try {
            return selector.evaluate()
        } catch (ex: Exception) {
            throw context.exception(XProcError.xdBadType(ex.message ?: ""), ex)
        }
    }

    fun xpathPromote(value: XdmValue, type: QName): XdmValue {
        if (type.namespaceUri != NsXs.namespace) {
            throw context.exception(XProcError.xiImpossible("Attempt to promote to non-xs type"))
        }
        if (value.underlyingValue !is AtomicValue && value != XdmEmptySequence.getInstance()) {
            throw context.exception(XProcError.xiImpossible("Attempt to promote non-atomic: ${value}"))
        }

        val curType = (value.underlyingValue as AtomicValue).primitiveType

        if (curType == BuiltInAtomicType.ANY_ATOMIC || curType == BuiltInAtomicType.UNTYPED_ATOMIC) {
            return xpathCastAs(value, type)
        }

        if (curType.isNumericType && (type in NsXs.numericTypes)) {
            return xpathCastAs(value, type)
        }

        if (curType == BuiltInAtomicType.ANY_URI && type == NsXs.string) {
            return xpathCastAs(value, type)
        }

        if (curType == BuiltInAtomicType.STRING && (type == NsXs.anyURI || type == NsXs.NCName)) {
            return xpathCastAs(value, type)
        }

        return xpathTreatAs(value, type)
    }

    fun castAtomicAs(value: XdmAtomicValue, seqType: SequenceType?, inscopeNamespaces: Map<String, NamespaceUri>): XdmAtomicValue {
        if (seqType == null) {
            return value
        }
        return castAtomicAs(value, seqType.itemType, inscopeNamespaces)
    }

    fun castAtomicAs(value: XdmAtomicValue, xsdtype: ItemType, inscopeNamespaces: Map<String, NamespaceUri>): XdmAtomicValue {
        if (xsdtype == ItemType.UNTYPED_ATOMIC || xsdtype == ItemType.STRING || xsdtype == ItemType.ANY_ITEM) {
            return value
        }

        if (xsdtype == ItemType.QNAME) {
            val qname = when (value.primitiveTypeName) {
                NsXs.string, NsXs.untypedAtomic -> XdmAtomicValue(parseQName(value.stringValue, inscopeNamespaces))
                NsXs.QName -> value
                else -> throw context.exception(XProcError.xdBadType(value.stringValue, xsdtype))
            }
            return qname
        }

        try {
            return XdmAtomicValue(value.stringValue, xsdtype)
        } catch (ex: Exception) {
            when (ex) {
                is SaxonApiException -> {
                    if (ex.message!!.contains("Invalid URI")) {
                        throw context.exception(XProcError.xdInvalidUri(value.stringValue))
                    }
                    throw context.exception(XProcError.xdBadType(value.stringValue, xsdtype))

                }
                else -> throw ex
            }
        }
    }

    fun forceQNameKeys(inputMap: MapItem): XdmMap {
        return forceQNameKeys(inputMap, context.inscopeNamespaces)
    }

    fun forceQNameKeys(inputMap: MapItem, inscopeNamespaces: Map<String, NamespaceUri>
    ): XdmMap {
        var map = XdmMap()
        for (pair in inputMap.keyValuePairs()) {
            when (pair.key.itemType) {
                BuiltInAtomicType.STRING -> {
                    val qname = parseQName(pair.key.stringValue, inscopeNamespaces)
                    map = map.put(XdmAtomicValue(qname), XdmValue.wrap(pair.value))
                }

                BuiltInAtomicType.QNAME -> {
                    val qvalue = pair.key as QNameValue
                    val key = QName(qvalue.prefix, qvalue.namespaceURI.toString(), qvalue.localName)
                    map = map.put(XdmAtomicValue(key), XdmValue.wrap(pair.value))
                }

                else -> {
                    throw RuntimeException("key isn't string or qname?")
                }
            }
        }
        return map
    }

    fun forceQNameKeys(inputMap: XdmMap): XdmMap {
        return forceQNameKeys(inputMap, context.inscopeNamespaces)
    }

    fun forceQNameKeys(inputMap: XdmMap, inscopeNamespaces: Map<String, NamespaceUri>
    ): XdmMap {
        var map = XdmMap()
        for (key in inputMap.keySet()) {
            val value = inputMap.get(key)
            val mapkey = when (key.underlyingValue.itemType) {
                BuiltInAtomicType.STRING -> parseQName(key.stringValue, inscopeNamespaces)
                BuiltInAtomicType.QNAME -> {
                    val qvalue = key.underlyingValue as QNameValue
                    QName(qvalue.prefix, qvalue.namespaceURI.toString(), qvalue.localName)
                }

                else -> throw RuntimeException("key isn't string or qname?")
            }

            if (mapkey == Ns.serialization) {
                if (value is XdmMap) {
                    try {
                        map = map.put(XdmAtomicValue(mapkey), forceQNameKeys(value, inscopeNamespaces))
                    } catch (ex: XProcException) {
                        if (ex.error.code == NsErr.xd(36)) {
                            val name = ex.error.details.getOrNull(0)
                            if (name is String) {
                                throw context.exception(XProcError.xdInvalidSerialization(name))
                            }
                            throw context.exception(XProcError.xdInvalidSerialization())
                        }
                    }
                } else {
                    throw context.exception(XProcError.xdInvalidSerialization())
                }
            } else {
                map = map.put(XdmAtomicValue(mapkey), value)
            }
        }
        return map
    }

    fun getQNameFromStructuredQName(qname: StructuredQName): QName {
        if (qname.prefix == "") {
            return QName(qname.namespaceUri, qname.localPart)
        }
        return QName(qname.namespaceUri, "${qname.prefix}:${qname.localPart}")
    }
}