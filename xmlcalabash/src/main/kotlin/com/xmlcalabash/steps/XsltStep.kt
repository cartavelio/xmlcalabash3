package com.xmlcalabash.steps

import com.xmlcalabash.documents.DocumentProperties
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.io.MediaType
import com.xmlcalabash.namespace.Ns
import com.xmlcalabash.namespace.NsCx
import com.xmlcalabash.namespace.NsFn
import com.xmlcalabash.resourcecache.CompiledResourceType
import com.xmlcalabash.resourcecache.CompiledXsltResource
import com.xmlcalabash.runtime.XProcStepConfiguration
import com.xmlcalabash.runtime.parameters.RuntimeStepParameters
import com.xmlcalabash.util.*
import net.sf.saxon.Configuration
import net.sf.saxon.event.PipelineConfiguration
import net.sf.saxon.event.Receiver
import net.sf.saxon.expr.XPathContext
import net.sf.saxon.expr.instruct.TerminationException
import net.sf.saxon.functions.Error
import net.sf.saxon.functions.ResolveURI
import net.sf.saxon.lib.ResultDocumentResolver
import net.sf.saxon.lib.SaxonOutputKeys
import net.sf.saxon.om.NodeInfo
import net.sf.saxon.om.StructuredQName
import net.sf.saxon.s9api.*
import net.sf.saxon.serialize.CharacterMapIndex
import net.sf.saxon.serialize.SerializationProperties
import net.sf.saxon.trans.XPathException
import net.sf.saxon.tree.wrapper.RebasedDocument
import net.sf.saxon.type.StringConverter
import java.net.URI

open class XsltStep(): AbstractAtomicStep() {
    companion object {
        val BUILD_TREE = ValueUtils.parseClarkName(SaxonOutputKeys.BUILD_TREE)
    }

    val sources = mutableListOf<XProcDocument>()
    private var stylesheetDocument: XProcDocument? = null
    var stylesheet: XProcDocument
        get() = stylesheetDocument ?: throw IllegalStateException("No active stylesheet")
        set(value) { stylesheetDocument = value }
    lateinit var errorReporter: SaxonErrorReporter

    val parameters = mutableMapOf<QName,XdmValue>()
    val staticParameters = mutableMapOf<QName,XdmValue>()
    var globalContextItem: XProcDocument? = null
    var populateDefaultCollection = false
    var initialMode: QName? = null
    var templateName: QName? = null
    val templateParameters = mutableMapOf<QName,XdmValue>()
    val templateTunnelParameters = mutableMapOf<QName,XdmValue>()
    var outputBaseUri: URI? = null

    var terminationError: XProcError? = null
    var forceEmptyGlobalContextItem = false

    private lateinit var stepName: String
    private var cachedStylesheet = false

    private var primaryDestination: Destination? = null
    private var primaryOutputProperties = mutableMapOf<QName, XdmValue>()
    private var characterMaps: CharacterMapIndex? = null

    init {
        expectedExtensionAttributes.addAll(listOf(NsCx.cacheStylesheet, NsCx.emptyGlobalContext))
    }

    override fun setup(stepConfig: XProcStepConfiguration, receiver: com.xmlcalabash.runtime.api.Receiver, stepParams: RuntimeStepParameters) {
        super.setup(stepConfig, receiver, stepParams)
        stepName = stepParams.stepName
        val reporter = SaxonErrorReporter(stepConfig)
        errorReporter = reporter
        // Capturing this step here retains its inputs through the shared configuration.
        stepConfig.saxonConfig.configuration.setErrorReporterFactory { _ -> reporter }
    }

    override fun extensionAttributes(attributes: Map<QName, String>, staticOptions: Map<QName, XdmValue>) {
        cachedStylesheet = extensionAttributeBooleanValue(attributes, NsCx.cacheStylesheet, staticOptions)
        forceEmptyGlobalContextItem = extensionAttributeBooleanValue(attributes, NsCx.emptyGlobalContext, staticOptions)
    }

    override fun run() {
        try {
            runTransformation()
        } finally {
            releaseTransformation()
        }
    }

    private fun runTransformation() {
        super.run()
        sources.addAll(queues["source"]!!)
        stylesheet = queues["stylesheet"]!!.first()

        parameters.putAll(qnameMapBinding(Ns.parameters))
        staticParameters.putAll(qnameMapBinding(Ns.staticParameters))
        populateDefaultCollection = booleanBinding(Ns.populateDefaultCollection) ?: false
        initialMode = qnameBinding(Ns.initialMode)
        templateName = qnameBinding(Ns.templateName)
        templateParameters.putAll(qnameMapBinding(Ns.templateParameters))
        templateTunnelParameters.putAll(qnameMapBinding(Ns.templateTunnelParameters))
        outputBaseUri = uriBinding(Ns.outputBaseUri)
        var version = stringBinding(Ns.version)

        if (templateName == null) {
            if (templateParameters.isNotEmpty() || templateTunnelParameters.isNotEmpty()) {
                throw IllegalArgumentException("Template parameters only allowed with template-name")
            }
        }

        val gcValue = options[Ns.globalContextItem]!!.value
        if (gcValue != XdmEmptySequence.getInstance()) {
            globalContextItem = XProcDocument.ofValue(gcValue,
                options[Ns.globalContextItem]!!.context, MediaType.OCTET_STREAM, DocumentProperties())
        }

        if (version == null) {
            val root = S9Api.firstElement(stylesheet.value as XdmNode)
            version = root?.getAttributeValue(Ns.version)
        }

        when (version) {
            "3.0" -> xslt30()
            "2.0" -> xslt20()
            "1.0" -> xslt10()
            else -> throw stepConfig.exception(XProcError.xcVersionNotAvailable(version ?: "null"))
        }
    }

    override fun reset() {
        super.reset()
        releaseTransformation()
        forceEmptyGlobalContextItem = false
    }

    private fun releaseTransformation() {
        sources.clear()
        stylesheetDocument = null

        parameters.clear()
        staticParameters.clear()
        globalContextItem = null
        populateDefaultCollection = false
        initialMode = null
        templateName = null
        templateParameters.clear()
        templateTunnelParameters.clear()
        outputBaseUri = null
        terminationError = null
        primaryDestination = null
        primaryOutputProperties.clear()
        characterMaps = null
        if (::errorReporter.isInitialized) {
            errorReporter.clear()
        }
    }

    private fun xslt30() {
        if (globalContextItem != null && forceEmptyGlobalContextItem) {
            stepConfig.warn { "cx:empty-global-context is ignored if an explicit global context item is specified" }
        }
        if (globalContextItem == null && sources.size == 1 && !forceEmptyGlobalContextItem) {
            globalContextItem = sources[0]
        }
        runXsltProcessor(sources.firstOrNull(), 3)
    }

    private fun xslt20() {
        if (globalContextItem != null) {
            stepConfig.info { "Global context item doesn't apply to XSLT 2.0"}
            globalContextItem = null
        }

        for (doc in sources) {
            if (doc.contentType == null) {
                throw stepConfig.exception(XProcError.xcXsltInputNot20Compatible())
            }
            if (doc.contentType!!.classification() !in listOf(MediaClassification.XML, MediaClassification.XHTML,
                    MediaClassification.HTML, MediaClassification.TEXT)) {
                throw stepConfig.exception(XProcError.xcXsltInputNot20Compatible(doc.contentType!!))
            }
        }

        for ((name, value) in parameters) {
            when (value) {
                is XdmAtomicValue, is XdmNode -> Unit
                is XdmMap -> throw stepConfig.exception(XProcError.xcXsltParameterNot20Compatible(name, "map"))
                is XdmArray -> throw stepConfig.exception(XProcError.xcXsltParameterNot20Compatible(name, "array"))
                is XdmFunctionItem -> throw stepConfig.exception(XProcError.xcXsltParameterNot20Compatible(name, "function"))
                else -> {
                    stepConfig.debug { "Unexpected parameter type: ${value} passed to p:xslt (2.0)"}
                }
            }
        }

        runXsltProcessor(sources.firstOrNull(), 2)
    }

    private fun runXsltProcessor(document: XProcDocument?, version: Int) {
        val processor = stepConfig.processor
        val config = processor.underlyingConfiguration

        val collectionFinder = config.collectionFinder
        val unparsedTextURIResolver = config.unparsedTextURIResolver

        val manager = stepConfig.processor.getSchemaManager()
        if (manager != null) {
            manager.errorReporter = errorReporter
            manager.schemaURIResolver = XsdResolver(stepConfig)
        }

        val exec = try {
            getCompiledStylesheet()
        } catch (sae: Exception) {
            var cause: QName? = null;
            if (sae.cause != null && sae.cause is XPathException) {
                val sname = (sae.cause as XPathException).errorCodeQName
                if (sname != null) {
                    cause = QName(sname)
                }
            }

            when (cause) {
                null -> Unit
                NsFn.errXTMM9000 -> throw stepConfig.exception(XProcError.xcXsltUserTermination(sae.message!!))
                NsFn.errXTDE0040 -> throw stepConfig.exception(XProcError.xcXsltNoTemplate(templateName!!))
                else -> throw stepConfig.exception(XProcError.xcXsltRuntimeError(sae.message!!))
            }

            val err = if (errorReporter.errorMessages.isNotEmpty()) {
                val error = errorReporter.errorMessages.first()
                val xerror = XProcError.xcXsltCompileError(error.message(), sae, errorReporter.error!!.errorCode)
                xerror.updateAt(error.location)
                xerror.updateAtInput(error.inputLocation)
                xerror
            } else {
                XProcError.xcXsltCompileError(sae.message ?: "(no error message)", sae)
            }

            err.updateReports(errorReporter.errorMessages)
            throw stepConfig.exception(err, sae)
        }

        lateinit var transformer: Xslt30Transformer
        synchronized(exec) {
            transformer = exec.load30()
        }

        transformer.setSchemaValidationMode(ValidationMode.DEFAULT)
        transformer.errorReporter = errorReporter
        transformer.getUnderlyingController().setUnparsedTextURIResolver(unparsedTextURIResolver)

        transformer.resourceResolver = stepConfig.environment.documentManager
        transformer.setResultDocumentHandler(DocumentHandler())
        transformer.setStylesheetParameters(parameters)

        if (populateDefaultCollection) {
            transformer.underlyingController.setDefaultCollection(XProcCollectionFinder.DEFAULT)
            val docs = mutableListOf<XProcDocument>()
            for (doc in sources) {
                if (doc.value is XdmNode) {
                    docs.add(doc)
                }
            }
            transformer.underlyingController.setCollectionFinder(XProcCollectionFinder(docs, collectionFinder))
        }

        val inputSelection = if (document != null) {
            var sel: XdmValue = XdmEmptySequence.getInstance()
            for ((index, doc) in sources.withIndex()) {
                if (version == 3 || index == 0) {
                    sel = sel.append(doc.value)
                }
            }
            sel
        } else {
            XdmEmptySequence.getInstance()
        }

        transformer.setMessageHandler { message ->
            val report = if (message.isTerminate) {
                Report(Verbosity.ERROR, stepConfig, message)
            } else {
                Report(Verbosity.INFO, stepConfig, message)
            }
            report.addDetail(Ns.code, "Q{${message.errorCode.namespaceUri}}${message.errorCode.localName}")
            if (!stepParams.stepName.startsWith("!")) {
                report.addDetail(Ns.stepName, stepParams.stepName)
            }
            stepConfig.environment.messageReporter.report(report.severity) { report }

            if (message.isTerminate) {
                terminationError = XProcError.xcXsltUserTermination(message.content.stringValue)
                    .at(stepParams.location).at(message.location)
            }
        }

        val documentResolver = MyResultDocumentResolver(processor.underlyingConfiguration)
        transformer.underlyingController.setResultDocumentResolver(documentResolver)

        val texec = transformer.underlyingController.executable

        primaryOutputProperties.putAll(S9Api.serializationPropertyMap(texec.primarySerializationProperties))
        characterMaps = texec.characterMapIndex

        var buildTree = false
        if (primaryOutputProperties.contains(BUILD_TREE)) {
            buildTree = ValueUtils.isTrue(primaryOutputProperties.get(BUILD_TREE))
        } else {
            val method = primaryOutputProperties.get(Ns.method)
            if (method != null) {
                buildTree = listOf("xml", "html", "xhtml", "text").contains(method.toString())
            } else {
                buildTree = true
            }
        }
        primaryDestination = if (buildTree) {
            XdmDestination()
        } else {
            RawDestination()
        }

        if (initialMode != null) {
            try {
                transformer.setInitialMode(initialMode!!)
            } catch (sae: SaxonApiException) {
                throw stepConfig.exception(XProcError.xcXsltNoMode(initialMode!!, sae.message!!))
            }
        }

        if (outputBaseUri != null) {
            if (stepConfig.baseUri != null) {
                transformer.setBaseOutputURI(stepConfig.baseUri!!.resolve(outputBaseUri!!).toString())
            } else {
                transformer.setBaseOutputURI(outputBaseUri!!.toString())
            }
        } else {
            if (document != null) {
                if (document.properties.baseURI != null) {
                    transformer.setBaseOutputURI(document.properties.baseURI.toString())
                } else if (document.value is XdmNode) {
                    val base = (document.value as XdmNode).baseURI
                    if (base != null) {
                        transformer.setBaseOutputURI(base.toString())
                    }
                }
            } else {
                if (stylesheet.baseURI != null) {
                    transformer.setBaseOutputURI(stylesheet.baseURI.toString())
                }
            }
        }

        if (globalContextItem != null && globalContextItem!!.value != XdmEmptySequence.getInstance()) {
            transformer.setGlobalContextItem(globalContextItem!!.value as XdmItem)
        }

        if (version != 3 && document != null && document.value != XdmEmptySequence.getInstance()) {
            transformer.setGlobalContextItem(document.value as XdmItem)
        }

        try {
            if (templateName != null) {
                transformer.setInitialTemplateParameters<XdmValue>(templateParameters, false)
                transformer.setInitialTemplateParameters<XdmValue>(templateTunnelParameters, true)
                transformer.callTemplate(templateName!!, primaryDestination)
            } else {
                transformer.applyTemplates(inputSelection, primaryDestination)
            }
        } catch (ex: SaxonApiException) {
            // Generally speaking, we can get more useful information from the error reporter
            val errors = errorReporter.errorMessages
            val location = errors.firstOrNull()?.location ?: com.xmlcalabash.datamodel.Location.NULL

            val xerror = if (ex.cause is Error.UserDefinedXPathException || ex.cause is TerminationException) {
                terminationError ?: XProcError.xcXsltUserTermination(ex.message ?: "")
            } else {
                if (ex.errorCode == NsFn.errXTDE0040) {
                    XProcError.xcXsltNoTemplate(templateName!!)
                } else {
                    XProcError.xcXsltRuntimeError(ex.message ?: "")
                }
            }

            xerror.updateAt(location)
            xerror.updateReports(errors)
            throw stepConfig.exception(xerror, ex);
        }

        val props = DocumentProperties()
        if (primaryOutputProperties.isNotEmpty()) {
            if (primaryOutputProperties.containsKey(Ns.useCharacterMaps)) {
                val characterMap = resolveCharacterMapNames(primaryOutputProperties[Ns.useCharacterMaps]!!.underlyingValue.stringValue)
                props.setSerialization(serializationProperties(primaryOutputProperties, characterMap))
            } else {
                props.setSerialization(serializationProperties(primaryOutputProperties))
            }
        }

        when (primaryDestination) {
            is RawDestination -> {
                val seq = mutableListOf<XdmValue>()
                val raw = primaryDestination as RawDestination
                val iter = raw.xdmValue.iterator()
                while (iter.hasNext()) {
                    seq.add(iter.next())
                }

                if (seq.size == 1 && seq.first() is XdmNode) {
                    var result = seq.first() as XdmNode
                    if (result.baseURI != null) {
                        props[Ns.baseUri] = result.baseURI
                        result = S9Api.adjustBaseUri(result, result.baseURI)
                    }
                    val doc = if (ValueUtils.contentClassification(result) == MediaType.TEXT) {
                        XProcDocument.ofText(result, stepConfig, MediaType.TEXT, props)
                    } else {
                        XProcDocument.ofXml(result, stepConfig, props)
                    }
                    receiver.output("result", doc)
                } else {
                    for (item in seq) {
                        val doc = XProcDocument.ofValue(item, stepConfig, MediaType.JSON, props)
                        receiver.output("result", doc)
                    }
                }
            }
            is XdmDestination -> {
                var tree = (primaryDestination as XdmDestination).xdmNode
                if (tree.baseURI != null) {
                    tree = S9Api.adjustBaseUri(tree, tree.baseURI);
                    props[Ns.baseUri] = tree.baseURI
                    props[Ns.contentType] =  serializationContentType(primaryOutputProperties, ValueUtils.contentClassification(tree) ?: MediaType.XML)
                    val doc = XProcDocument.ofXml(tree, stepConfig, props)
                    receiver.output("result", doc)
                } else {
                    receiver.output("result", XProcDocument.ofXml(tree, stepConfig))
                }
            }
        }

        for ((uri, result) in documentResolver.results) {
            val destination = result.first
            val serprops = result.second

            when (destination) {
                is RawDestination -> {
                    val iter = destination.xdmValue.iterator()
                    val items = mutableListOf<XdmItem>()
                    while (iter.hasNext()) {
                        items.add(iter.next())
                    }

                    if (items.isEmpty()) {
                        val props = DocumentProperties()
                        if (serprops.isNotEmpty()) {
                            props[Ns.serialization] = TypeUtils.asXdmMap(serprops)
                        }
                        receiver.output("secondary", XProcDocument.ofText(XdmEmptySequence.getInstance(), stepConfig, MediaType.XML, props))
                    } else {
                        consumeSecondary(items, uri, serprops)
                    }
                }
                is XdmDestination -> {
                    consumeSecondary(listOf(destination.xdmNode), uri, serprops)
                }
            }
        }
    }

    private fun getCompiledStylesheet(): XsltExecutable {
        if (cachedStylesheet && stylesheet.baseURI != null) {
            if (stepConfig.compiledResourceCache.contains(stepName, stylesheet.baseURI!!)) {
                val rsrc = stepConfig.compiledResourceCache.get(stepName, stylesheet.baseURI!!)!!
                if (rsrc.type == CompiledResourceType.XSLT) {
                    return (rsrc as CompiledXsltResource).exec
                }
            }
        }

        val processor = stepConfig.processor
        val compiler = processor.newXsltCompiler()
        compiler.isSchemaAware = processor.isSchemaAware
        compiler.errorReporter = errorReporter
        compiler.resourceResolver = stepConfig.environment.documentManager

        for ((name, value) in staticParameters) {
            compiler.setParameter(name, value)
        }

        val exec = compiler.compile((stylesheet.value as XdmNode).asSource())
        if (cachedStylesheet && stylesheet.baseURI != null) {
           stepConfig.compiledResourceCache.put(stepName, stylesheet.baseURI!!, CompiledXsltResource(exec))
        }

        return exec
    }

    private fun resolveCharacterMapNames(mapNames: String): XdmMap {
        var characterMap = XdmMap()
        val mapList = mapNames.trim().split("\\s+".toRegex()).distinct()
        for (clarkName in mapList) {
            val name =  StructuredQName.fromClarkName(clarkName)
            val cmap = characterMaps!!.getCharacterMap(name)
            if (cmap != null) {
                for (codepoint in cmap.map.keySet()) {
                    val str = cmap.map.get(codepoint)
                    val chars = Character.toChars(codepoint)
                    if (chars.size != 1) {
                        throw IllegalArgumentException("Codepoint is not a single character: ${codepoint}")
                    }
                    characterMap = characterMap.put(XdmAtomicValue("${chars[0]}"), XdmAtomicValue(str))
                }
            }
        }

        return characterMap
    }

    private fun consumeSecondary(results: List<XdmItem>, uri: URI, serprops: Map<QName,XdmValue>) {
        val prop = DocumentProperties()
        prop[Ns.baseUri] = uri
        if (serprops.isNotEmpty()) {
            prop[Ns.serialization] = serializationProperties(serprops)
        }

        if (results.get(0) is XdmNode) {
            // Sigh. Secondary output documents don't have the correct intrinsic base URI,
            // so we rebuild documents around them where we can with the correct URI.
            // Also make sure they're always documents, not just elements.
            val builder = SaxonTreeBuilder(stepConfig)
            builder.startDocument(uri)
            for (item in results) {
                if (item is XdmNode) {
                    builder.addSubtree(S9Api.adjustBaseUri(item, uri))
                } else {
                    builder.addSubtree(item)
                }
            }
            builder.endDocument()
            val doc = builder.result

            prop[Ns.contentType] = serializationContentType(serprops, ValueUtils.contentClassification(doc) ?: MediaType.XML)

            if (ValueUtils.contentClassification(doc) == MediaType.TEXT) {
                receiver.output("secondary", XProcDocument.ofText(doc, stepConfig, MediaType.TEXT, prop))
            } else {
                receiver.output("secondary", XProcDocument.ofXml(doc, stepConfig, prop))
            }
        } else {
            for (item in results) {
                val doc = XProcDocument.ofValue(item, stepConfig, MediaType.JSON, prop)
                receiver.output("secondary", doc)
            }
        }
    }

    private fun serializationProperties(props: Map<QName,XdmValue>, characterMap: XdmMap? = null): XdmMap {
        var serprop = XdmMap()

        var charMap = characterMap
        for ((name, value) in props) {
            if (name == Ns.useCharacterMaps) {
                if (value is XdmMap) {
                    charMap = value
                    continue
                }
            }

            val strval = value.underlyingValue.stringValue
            if (strval == "yes" || strval == "no") {
                // Hack; we should check if the property is boolean...but what about extension properties?
                serprop = serprop.put(XdmAtomicValue(name), XdmAtomicValue(strval == "yes"))
            } else {
                serprop = serprop.put(XdmAtomicValue(name), value)
            }
        }
        if (charMap != null && !charMap.isEmptyMap()) {
            serprop = serprop.put(XdmAtomicValue(Ns.useCharacterMaps), charMap)
        }
        return serprop
    }

    private fun serializationContentType(props: Map<QName,XdmValue>, default: MediaType): MediaType {
        if (!props.containsKey(Ns.method)) {
            return default
        }

        val method = props[Ns.method]!!.underlyingValue.stringValue
        when (method) {
            "xml" -> return MediaType.XML
            "html" -> return MediaType.HTML
            "xhtml" -> return MediaType.XHTML
            "text" -> return MediaType.TEXT
            "json" -> return MediaType.JSON
            else -> return default
        }
    }

    private fun xslt10() {
        throw stepConfig.exception(XProcError.xcVersionNotAvailable("1.0"))
    }

    override fun toString(): String = "p:xslt"

    inner class DocumentHandler(): (URI) -> Destination {
        override fun invoke(uri: URI): Destination {
            val xdmResult = XdmDestination()
            xdmResult.setBaseURI(uri)
            xdmResult.onClose(DocumentCloseAction(uri, xdmResult))
            return xdmResult
        }
    }

    inner class BaseURIMapper(val origBase: String?): (NodeInfo) -> String {
        override fun invoke(node: NodeInfo): String {
            var base = node.baseURI
            if (origBase != null && (base == null || base == "")) {
                base = origBase
            }
            return base
        }
    }

    inner class SystemIdMapper(): (NodeInfo) -> String {
        // This is a nop for now
        override fun invoke(node: NodeInfo): String {
            return node.systemId
        }
    }

    inner class DocumentCloseAction(val uri: URI, val destination: XdmDestination): Action {
        override fun act() {
            var doc = destination.xdmNode
            val bmapper = BaseURIMapper(doc.baseURI.toASCIIString())
            val smapper = SystemIdMapper()
            val treeinfo = doc.underlyingNode.treeInfo
            val rebaser = RebasedDocument(treeinfo, bmapper, smapper)
            val xfixbase = rebaser.wrap(doc.underlyingNode)
            doc = XdmNode(xfixbase)

            // FIXME: what should the properties be?
            receiver.output("secondary", XProcDocument.ofXml(doc, stepConfig))
        }
    }

    inner class MyResultDocumentResolver(val sconfig: Configuration): ResultDocumentResolver {
        val results = mutableMapOf<URI, Pair<Destination, MutableMap<QName, XdmValue>>>()

        override fun resolve(context: XPathContext, href: String, baseUri: String, properties: SerializationProperties): Receiver {
            synchronized(results) {
                val tree = properties.getProperty(SaxonOutputKeys.BUILD_TREE)
                val uri = ResolveURI.makeAbsolute(href, baseUri)
                val destination = if (tree == "yes") {
                    XdmDestination()
                } else {
                    RawDestination()
                }

                val xprocProps = mutableMapOf<QName, XdmValue>()

                if (properties.getProperty("use-character-maps") != null) {
                    var characterMap = resolveCharacterMapNames(properties.getProperty("use-character-maps"))
                    xprocProps[Ns.useCharacterMaps] = characterMap
                }

                properties.properties.forEach { (anyName, anyValue) ->
                    val name = anyName.toString()
                    val value = anyValue.toString()

                    val qname = if (name.startsWith("{")) {
                        val pos = name.lastIndexOf("}")
                        QName("", name.substring(1, pos), name.substring(pos+1))
                    } else {
                        QName(name)
                    }

                    // We've already dealt with character maps above
                    if (qname != Ns.useCharacterMaps) {
                        val untypedValue = StringConverter.StringToUntypedAtomic().convert(XdmAtomicValue(value).underlyingValue)
                        xprocProps[qname] = XdmAtomicValue.wrap(untypedValue)
                    }
                }

                results[uri] = Pair(destination, xprocProps)

                val pc = PipelineConfiguration(sconfig)
                return destination.getReceiver(pc, properties);
            }
        }
    }
}
