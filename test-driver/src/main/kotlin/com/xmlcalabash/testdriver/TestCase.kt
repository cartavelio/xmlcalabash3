package com.xmlcalabash.testdriver

import com.xmlcalabash.XmlCalabash
import com.xmlcalabash.XmlCalabashBuilder
import com.xmlcalabash.app.XmlCalabashCli
import com.xmlcalabash.documents.XProcBinaryDocument
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.exceptions.DefaultErrorExplanation
import com.xmlcalabash.exceptions.XProcError
import com.xmlcalabash.exceptions.XProcException
import com.xmlcalabash.io.BasicDocumentLoader
import com.xmlcalabash.io.DocumentWriter
import com.xmlcalabash.io.MimeDocumentLoader
import com.xmlcalabash.namespace.Ns
import com.xmlcalabash.namespace.NsCx
import com.xmlcalabash.namespace.NsXml
import com.xmlcalabash.namespace.NsXs
import com.xmlcalabash.util.*
import net.sf.saxon.Configuration
import net.sf.saxon.event.ReceiverOption
import net.sf.saxon.expr.parser.ExpressionTool
import net.sf.saxon.expr.parser.ExpressionVisitor
import net.sf.saxon.expr.parser.RoleDiagnostic
import net.sf.saxon.expr.parser.Token
import net.sf.saxon.om.*
import net.sf.saxon.s9api.*
import net.sf.saxon.type.BuiltInAtomicType
import net.sf.saxon.value.HexBinaryValue
import org.apache.logging.log4j.kotlin.logger
import org.xml.sax.InputSource
import org.xmlresolver.ResolverFeature
import java.io.*
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.function.Supplier
import javax.xml.transform.sax.SAXSource
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.isNotEmpty
import kotlin.collections.iterator

class TestCase(val builder: XmlCalabashBuilder, val xmlCalabash: XmlCalabash, val testOptions: TestOptions, val testFile: File) {
    companion object {
        val isWindows = System.getProperty("os.name").startsWith("Windows")
        val ARGUMENTS = QName("arguments")
        val CODE = QName("code")
        val EXPECTED = QName("expected")
        val FEATURES = QName("features")
        val SRC = QName("src")
        val PORT = QName("port")
        val SELECT = QName("select")
        val PATH = QName("path")
        val LAST_MODIFIED = QName("last-modified")
        val READABLE = QName("readable")
        val WRITABLE = QName("writable")
        val HIDDEN = QName("hidden")
        val EXECUTABLE = QName("executable")
        val ENCODING = QName("encoding")
        val SERIALIZED = QName("serialized")

        private val showErrorExplanations = false
        private val commandLineTempDir = File("/tmp/xmlcalabash.rcl")

    }

    val pipelineBuilder = xmlCalabash.newPipelineBuilder()
    val testConfig = pipelineBuilder.stepConfig.copy()
    val messageReporter = testConfig.environment.messageReporter as BufferingMessageReporter

    var loaded = false

    var status = TestStatus(testFile, "NOTRUN")
    var singleTest = false
    var expected = "UNKNOWN"
    val errorCodes = mutableListOf<QName>()
    val features = mutableListOf<String>()
    var pipelineXml: XdmNode? = null
    val pipelineArguments = mutableListOf<String>()
    val inputs = mutableMapOf<String,MutableList<XdmNode>>()
    val options = mutableMapOf<QName,XProcDocument>()
    val staticOptions = mutableMapOf<QName,XProcDocument>()
    var schematron: XdmNode? = null
    var fileEnvironment: FileEnvironment? = null
    var elapsedSeconds: Double = -1.0
    var stderrOutput = ""
    var stdoutOutput = ""
    val catalogs = mutableListOf<String>()

    var stdoutBais: ByteArrayOutputStream? = null
    var stderrBais: ByteArrayOutputStream? = null
    var origOut: PrintStream? = null
    var origErr: PrintStream? = null
    var requiresUnreadableFiles = false
    var requiresUnwritableDirectory = false
    val UNSUPPORTED_FEATURES = mutableListOf<String>("xslt-1", "xquery_1_0")
    var serialized = false

    fun load() {
        if (System.getenv("XMLCALABASH_TEST_CHROME") == "false") {
            UNSUPPORTED_FEATURES.add("selenium-chrome")
        }
        if (!xmlCalabash.saxonConfiguration.configuration.isLicensedFeature(Configuration.LicenseFeature.SCHEMA_VALIDATION)) {
            UNSUPPORTED_FEATURES.add("p-validate-with-xsd")
            UNSUPPORTED_FEATURES.add("xslt-function-import")
            UNSUPPORTED_FEATURES.add("xquery-function-import")
            UNSUPPORTED_FEATURES.add("psvi-support")
        }
        if (ExtensionName.EAGER_URI_RESOLUTION !in xmlCalabash.config.extensions) {
            UNSUPPORTED_FEATURES.add("eager-uri-resolution")
        }

        loaded = true
        val builder = xmlCalabash.saxonConfiguration.processor.newDocumentBuilder()
        builder.isLineNumbering = xmlCalabash.config.lineNumbering
        val testXml = builder.build(testFile)
        loadTest(rootElement(testXml))
    }

    fun run() {
        if (features.isNotEmpty()) {
            for (feature in UNSUPPORTED_FEATURES) {
                if (feature in features) {
                    skip("Unsupported feature: ${feature}")
                    return
                }
            }
        }

        val saveOS = Urify.osname
        val saveSep = Urify.filesep
        val saveCwd = Urify.cwd
        if (features.contains("urify-windows") || features.contains("urify-non-windows")) {
            if (isWindows) {
                if (features.contains("urify-non-windows")) {
                    Urify.mockOs("MacOS", "/", null)
                }
            } else {
                if (features.contains("urify-windows")) {
                    Urify.mockOs("Windows", "\\", null)
                }
            }
        }

        if (fileEnvironment != null) {
            setupFileEnvironment(fileEnvironment!!)
        }

        if (isWindows && (requiresUnreadableFiles || requiresUnwritableDirectory)) {
            if (requiresUnreadableFiles) {
                skip("Unreadable files aren't supported on Windows")
            } else {
                skip("Unwritable directories aren't supported on Windows")
            }
            teardownFileEnvironment()
            return
        }

        if (pipelineArguments.isNotEmpty()) {
            runCommandLine()
            return
        }

        try {
            val parser = xmlCalabash.newXProcParser(pipelineBuilder)
            for ((name, value) in staticOptions) {
                parser.builder.option(name, value)
            }

            if (features.contains("send-mail")) {
                for (name in listOf(QName("SHOST"), QName("SMTPPORT"), QName("APIPORT"))) {
                    testOptions.options[name]?.let {
                        parser.builder.option(name, it)
                    }
                }
            }

            if (features.contains("p:http-request") || features.contains("webaccess") || features.contains("selenium")) {
                for (name in listOf(QName("WHOST"))) {
                    testOptions.options[name]?.let {
                        parser.builder.option(name, it)
                    }
                }
            }

            if (features.contains("elemental")) {
                for (name in listOf(QName("ELEMENTAL"))) {
                    testOptions.options[name]?.let {
                        parser.builder.option(name, it)
                    }
                }
            }

            messageReporter.clear()

            val treeBuilder = SaxonTreeBuilder(testConfig)
            treeBuilder.startDocument(pipelineXml!!.baseURI)
            treeBuilder.addSubtree(pipelineXml!!)
            treeBuilder.endDocument()
            val document = treeBuilder.result

            val decl = parser.parse(document)
            val runtime = decl.runtime()

            for (catalog in catalogs) {
                val tempfile = File.createTempFile("xmlcalabash-test", ".xml")
                tempfile.deleteOnExit()
                val printStream = PrintStream(tempfile.outputStream())
                printStream.println(catalog)
                printStream.close()

                val rconfig = runtime.environment.documentManager.resolver.configuration
                val addnlCatalogs = mutableListOf<String>()
                addnlCatalogs.addAll(rconfig.getFeature(ResolverFeature.CATALOG_ADDITIONS))
                addnlCatalogs.add(tempfile.absolutePath)
                rconfig.setFeature(ResolverFeature.CATALOG_ADDITIONS, addnlCatalogs)
            }

            val pipeline = runtime.executable()

            if (testOptions.outputGraph != null) {
                val description = runtime.description()
                val vis = VisualizerOutput(builder, xmlCalabash, description, File(testOptions.outputGraph!!))
                vis.xml()
                if (builder.graphviz.get() == null) {
                    logger.warn { "Cannot create SVG descriptions, graphviz is not configured" }
                } else {
                    vis.svg()
                }
            }

            for ((port, docs) in inputs) {
                for (doc in docs) {
                    pipeline.input(port, XProcDocument.ofXml(doc, testConfig))
                }
            }

            for ((name, value) in options) {
                pipeline.option(name, value)
            }

            var outputReceiver = BufferingReceiver()
            pipeline.receiver = outputReceiver

            if (testOptions.report != null) {
                startIO()
            }

            val start = System.nanoTime()
            try {
                pipeline.run()
                elapsedSeconds = (System.nanoTime() - start) / 1e9
                endIO()

                if (serialized) {
                    val serializedReceiver = BufferingReceiver()
                    for ((port, doclist) in outputReceiver.outputs) {
                        val serlist = mutableListOf<String>()
                        for (doc in doclist) {
                            val baos = ByteArrayOutputStream()
                            val writer = DocumentWriter(doc, baos)
                            writer.write()

                            val builder = SaxonTreeBuilder(doc.context.processor)
                            builder.startDocument(doc.baseURI)
                            builder.addStartElement(QName("serialization"))
                            builder.addText(baos.toString(StandardCharsets.UTF_8))
                            builder.addEndElement()
                            builder.endDocument()

                            val text = XProcDocument.ofXml(builder.result, doc.context)
                            serializedReceiver.output(port, text)
                        }
                    }
                    outputReceiver = serializedReceiver
                }

            } catch (e: Exception) {
                elapsedSeconds = (System.nanoTime() - start) / 1e9
                endIO()

                if (showErrorExplanations && e is XProcException) {
                    val printer = DefaultMessagePrinter()
                    printer.println("")
                    printer.println("${testFile}:")
                    printer.println("************************************************************")
                    val reporter = DefaultMessageReporter()
                    reporter.setMessagePrinter(printer)
                    val explain = DefaultErrorExplanation(reporter)
                    explain.report(e.error)
                    for (report in e.error.reports) {
                        explain.reporter.messagePrinter.println("  ${report}")
                    }
                    printer.println("------------------------------------------------------------")
                    explain.reportExplanation(e.error)
                    printer.println("************************************************************")
                }

                throw e
            }

            for (msg in messageReporter.messages(if (testOptions.debug) Verbosity.DEBUG else Verbosity.INFO)) {
                System.err.println(msg)
            }

            val result = outputReceiver.outputs["result"] ?: emptyList()

            // Save the result...
            if (testOptions.saveResults) {
                val parts = testFile.absolutePath.split(File.separator)
                val testfile = parts.last()
                val suite = parts[parts.size - 4]
                val resultsDir = File("build/test-results/${suite}/${testfile}/")
                resultsDir.mkdirs()
                for (index in 0 until result.size) {
                    val resultsFile = resultsDir.resolve("${testfile}.${index+1}.xml")
                    val printStream = PrintStream(resultsFile)
                    printStream.println(result[index].value)
                    printStream.close()
                }

            }

            if (singleTest) {
                for (index in 0 until result.size) {
                    if (result.size > 1) {
                        print("[${index}]: ")
                    }
                    println(result[index].value)
                }
            }

            val errors = if (schematron != null) {
                if (result.isEmpty()) {
                    listOf()
                } else {
                    validate(result[0].value)
                }
            } else {
                listOf()
            }

            if (errors.isNotEmpty()) {
                val bytes = ByteArrayOutputStream()
                val stream = PrintStream(bytes)

                for (index in 0 until result.size) {
                    stream.println("[${index}]: ")
                    result[index].serialize(stream, mapOf(Ns.indent to XdmAtomicValue(true)))
                    stream.println("----------------")

                    println("[${index}]: ")
                    result[index].serialize(System.out, mapOf(Ns.indent to XdmAtomicValue(true)))
                    println("----------------")
                }

                for (node in errors) {
                    stream.println(node.stringValue)
                }

                stream.close()
                stderrOutput += bytes.toString(StandardCharsets.UTF_8)

                fail(errors, messagesXml(messageReporter.messages(Verbosity.TRACE)))
            } else {
                if (expected == "pass" && result.isNotEmpty()) {
                    pass()
                } else {
                    fail(messagesXml(messageReporter.messages(Verbosity.TRACE)))
                }
            }
        } catch (ex: XProcException) {
            if (expected == "fail") {
                var ok = false
                for (code in errorCodes) {
                    ok = ok || ex.error.code == code
                }
                if (ok) {
                    pass()
                } else {
                    fail(ex.error, errorCodes, messagesXml(messageReporter.messages(Verbosity.TRACE)))
                }
            } else {
                if (singleTest) {
                    ex.printStackTrace()
                }
                fail(ex.error, messagesXml(messageReporter.messages(Verbosity.TRACE)))
            }
        } catch (ex: Exception) {
            if (singleTest) {
                ex.printStackTrace()
            }
            val error = XProcError.internal(999, ex)
            fail(error, messagesXml(messageReporter.messages(Verbosity.TRACE)))
        } catch (t: Throwable) {
            if (singleTest) {
                t.printStackTrace()
            }
            println("CRASH! ${testFile}")
            fail(messagesXml(messageReporter.messages(Verbosity.TRACE)))
        }

        if (features.contains("urify-windows") || features.contains("urify-non-windows")) {
            Urify.mockOs(saveOS, saveSep, saveCwd)
        }

        if (fileEnvironment != null) {
            teardownFileEnvironment()
        }
    }

    private fun runCommandLine() {
        val args = listOf(pipelineXml!!.baseURI.toString()) + pipelineArguments

        if (commandLineTempDir.exists() && commandLineTempDir.isDirectory) {
            commandLineTempDir.deleteRecursively()
        }

        commandLineTempDir.mkdirs()
        System.setProperty("user.dir", commandLineTempDir.absolutePath)

        val captureOutput = PrintStream(File(commandLineTempDir, "_stdout"))
        val saveOutput = System.out

        try {
            // Note: you must specify --pipe on the command line. If you don't, the
            // default output receiver writes directly to the file with fd=1 and that
            // circumvents this attempt to set the output.
            System.setOut(captureOutput)
            val start = System.nanoTime()
            XmlCalabashCli.runThrowingException(args.toTypedArray())
            elapsedSeconds = (System.nanoTime() - start) / 1e9
        } catch (ex: XProcException) {
            if (expected == "fail") {
                var ok = false
                for (code in errorCodes) {
                    ok = ok || ex.error.code == code
                }
                if (ok) {
                    pass()
                } else {
                    fail(ex.error, errorCodes, messagesXml(messageReporter.messages(Verbosity.TRACE)))
                }
            } else {
                if (singleTest) {
                    ex.printStackTrace()
                }
                fail(ex.error, messagesXml(messageReporter.messages(Verbosity.TRACE)))
            }
        } catch (ex: Exception) {
            if (singleTest) {
                ex.printStackTrace()
            }
            val error = XProcError.internal(999, ex)
            fail(error, messagesXml(messageReporter.messages(Verbosity.TRACE)))
        } catch (t: Throwable) {
            if (singleTest) {
                t.printStackTrace()
            }
            println("CRASH! ${testFile}")
            fail(messagesXml(messageReporter.messages(Verbosity.TRACE)))
        } finally {
            System.setOut(saveOutput)
        }
        captureOutput.close()

        if (schematron == null) {
            return
        }

        val result = packageDirectory(commandLineTempDir)

        if (singleTest) {
            println("[0]: ")
            println(result)
        }

        val errors = validate(result)

        if (errors.isNotEmpty()) {
            val bytes = ByteArrayOutputStream()
            val stream = PrintStream(bytes)
            stream.println("[0]: ")
            stream.println(result)
            stream.println("----------------")

            for (node in errors) {
                stream.println(node.stringValue)
            }

            stream.close()
            stderrOutput += bytes.toString(StandardCharsets.UTF_8)
            fail(errors, messagesXml(messageReporter.messages(Verbosity.TRACE)))
        } else {
            if (expected == "pass") {
                pass()
            } else {
                fail(messagesXml(messageReporter.messages(Verbosity.TRACE)))
            }
        }
    }

    private fun packageDirectory(tempdir: File): XdmNode {
        val builder = SaxonTreeBuilder(testConfig)
        builder.startDocument(URI(tempdir.absolutePath + "/"))

        var amap: AttributeMap = EmptyAttributeMap.getInstance()
        amap = amap.put(attributeInfo(QName(NsXml.namespace,"xml:base"), tempdir.absolutePath + "/"))
        builder.addStartElement(QName("directory"), amap)
        Files.walk(Paths.get(tempdir.absolutePath)).use { stream ->
            stream.filter { path: Path? -> Files.isRegularFile(path) }
                .forEach { filename: Path? -> processFile(builder, filename!!) }
        }
        builder.addEndElement()
        builder.endDocument()
        return builder.result
    }

    private fun processFile(builder: SaxonTreeBuilder, path: Path) {
        val bytes = path.toFile().readBytes()
        val text = try {
            bytes.toString(StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            null
        }

        if (text != null && text.startsWith("Server: ")) {
            processMime(builder, path, bytes.size)
            return
        }

        // Gawd this is awful. I can't be sure the content type will be guessed correctly
        // from the filename, so we have to try to sniff the content. This is a terrible
        // idea generally, but it's a test driver, so ...
        var contentType = "application/octet-stream"
        if (bytes.size > 8 && bytes[0].toInt() == -119 && bytes[1].toInt() == 80 && bytes[2].toInt() == 78 && bytes[3].toInt() == 71
            && bytes[4].toInt() == 13 && bytes[5].toInt() == 10 && bytes[6].toInt() == 26 && bytes[7].toInt() == 10) {
            contentType = "image/png"
        } else {
            if (bytes.size == 0) {
                contentType = "text/plain"
            } else {
                if (bytes[0] == '<'.code.toByte()) {
                    contentType = "application/xml"
                } else if (bytes[0] == '{'.code.toByte() || bytes[0] == '['.code.toByte()) {
                    contentType = "application/json"
                } else {
                    var binary = false
                    for (index in 0 until bytes.size.coerceAtMost(1024)) {
                        val ch = bytes[index].toInt()
                        if ((ch < 32 && (ch != 10 && ch != 13)) || ch > 126) {
                            binary = true
                            break
                        }
                    }
                    if (!binary) {
                        contentType = "text/plain"
                    }
                }
            }
        }

        var amap: AttributeMap = EmptyAttributeMap.getInstance()

        val filepath = path.toAbsolutePath().toString().substring(commandLineTempDir.absolutePath.length + 1)
        amap = amap.put(attributeInfo(QName("uri"), filepath))

        amap = amap.put(attributeInfo(QName("content-type"), contentType))
        amap = amap.put(attributeInfo(QName("size"), bytes.size.toString()))
        builder.addStartElement(QName("file"), amap)

        if (contentType == "application/xml") {
            val destination = XdmDestination()
            val dbuilder = builder.processor.newDocumentBuilder()
            dbuilder.isLineNumbering = xmlCalabash.config.lineNumbering
            dbuilder.parse(path.toFile(), destination)
            builder.addSubtree(destination.xdmNode)
            builder.addEndElement()
            return
        }

        if (contentType.startsWith("text/") || contentType == "application/json") {
            val stream = path.toFile().inputStream()
            stream.bufferedReader().use {
                builder.addText(it.readText())
            }
            builder.addEndElement()
            return
        }

        val xmlbytes = if (bytes.size > 32) {
            bytes.slice(IntRange(0, bytes.size.coerceAtMost(32))).toByteArray()
        } else {
            bytes
        }

        builder.addSubtree(XdmAtomicValue.wrap(HexBinaryValue(xmlbytes)))
        builder.addEndElement()
    }

    private fun processMime(builder: SaxonTreeBuilder, path: Path, mimeSize: Int) {
        val mime = MimeDocumentLoader(xmlCalabash)
        val input = mime.loadMultiplexed(path.toFile().inputStream(), emptyMap())

        var amap: AttributeMap = EmptyAttributeMap.getInstance()
        val filepath = path.toAbsolutePath().toString().substring(commandLineTempDir.absolutePath.length + 1)
        amap = amap.put(attributeInfo(QName("uri"), filepath))
        amap = amap.put(attributeInfo(QName("content-type"), "multipart/mixed"))
        amap = amap.put(attributeInfo(QName("size"), mimeSize.toString()))

        builder.addStartElement(QName("mime"), amap)
        for ((port, docs) in input) {
            for (doc in docs) {
                amap = EmptyAttributeMap.getInstance()
                amap = amap.put(attributeInfo(QName("port"), port))
                doc.baseURI?.let {
                    amap = amap.put(attributeInfo(QName("uri"), it.toString()))
                }
                doc.contentType?.let {
                    amap = amap.put(attributeInfo(QName("content-type"), it.toString()))
                }

                if (doc is XProcBinaryDocument) {
                    amap = amap.put(attributeInfo(QName("size"), doc.binaryValue.size.toString()))

                }

                builder.addStartElement(QName("part"), amap)

                builder.addStartElement(QName("headers"))
                for ((prop, value) in doc.properties.asMap()) {
                    if (prop == Ns.baseUri || prop == Ns.contentType) {
                        continue
                    }

                    if (prop == Ns.serialization && value is XdmMap && value.isEmptyMap()) {
                        continue
                    }

                    amap = EmptyAttributeMap.getInstance()
                    amap = amap.put(attributeInfo(QName("name"), prop.toString()))
                    builder.addStartElement(QName("header"), amap)

                    if (value is XdmMap || value is XdmArray) {
                        val baos = ByteArrayOutputStream()
                        val serializer = testConfig.processor.newSerializer(baos)
                        serializer.setOutputProperty(Serializer.Property.METHOD, "json")
                        serializer.serializeXdmValue(value)
                        builder.addText(baos.toByteArray().toString(StandardCharsets.UTF_8))
                    } else {
                        builder.addSubtree(value)
                    }

                    builder.addEndElement()
                }
                builder.addEndElement()

                builder.addStartElement(QName("body"))

                if (doc is XProcBinaryDocument) {
                    val xmlbytes = if (doc.binaryValue.size > 32) {
                        doc.binaryValue.slice(IntRange(0, doc.binaryValue.size.coerceAtMost(32))).toByteArray()
                    } else {
                        doc.binaryValue
                    }
                    builder.addSubtree(XdmAtomicValue.wrap(HexBinaryValue(xmlbytes)))
                } else {
                    builder.addSubtree(doc.value)
                }

                builder.addEndElement()
                builder.addEndElement()
            }
        }
        builder.addEndElement()
    }

    private fun startIO() {
        stdoutBais = ByteArrayOutputStream()
        stderrBais = ByteArrayOutputStream()
        val stdout = PrintStream(stdoutBais!!)
        val stderr = PrintStream(stderrBais!!)

        origOut = System.out
        origErr = System.err

        //System.setOut(stdout)
        //System.setErr(stderr)
    }

    private fun endIO() {
        if (origOut == null) {
            return
        }

        //System.setOut(origOut)
        //System.setErr(origErr)

        stderrOutput = stderrBais!!.toString(Charsets.UTF_8)
        if (stderrOutput != "") {
            println(stderrOutput)
        }

        stdoutOutput = stdoutBais!!.toString(Charsets.UTF_8)
        if (stdoutOutput != "") {
            println(stdoutOutput)
        }
    }

    private fun skip(reason: String) {
        status = TestStatus(testFile, "skip", reason)
    }

    private fun pass() {
        status = TestStatus(testFile, "pass")
        status.elapsed = elapsedSeconds
    }

    private fun fail(msgxml: XdmNode) {
        status = TestStatus(testFile, "fail")
        status.elapsed = elapsedSeconds
        status.messagesXml = msgxml
        status.stdError = stderrOutput
        status.stdOutput = stdoutOutput
    }

    private fun fail(error: XProcError, msgxml: XdmNode) {
        status = TestStatus(testFile, "fail", error)
        status.elapsed = elapsedSeconds
        status.messagesXml = msgxml
        status.stdError = stderrOutput
        status.stdOutput = stdoutOutput
    }

    private fun fail(errors: List<XdmNode>, msgxml: XdmNode) {
        status = TestStatus(testFile, "fail", errors)
        status.elapsed = elapsedSeconds
        status.messagesXml = msgxml
        status.stdError = stderrOutput
        status.stdOutput = stdoutOutput
    }

    private fun fail(error: XProcError, codes: List<QName>, msgxml: XdmNode) {
        status = TestStatus(testFile, "fail", error, codes)
        status.elapsed = elapsedSeconds
        status.messagesXml = msgxml
        status.stdError = stderrOutput
        status.stdOutput = stdoutOutput
    }

    private fun messagesXml(reports: List<Report>): XdmNode {
        val builder = SaxonTreeBuilder(xmlCalabash.saxonConfiguration.processor)
        builder.startDocument(null)
        builder.addStartElement(NsCx.messages)
        for (report in reports) {
            builder.addStartElement(NsCx.message, attributeMap(mapOf(
                Ns.level to "${report.severity}",
                Ns.message to report.message(),
                Ns.date to report.extraDetail[Ns.date]
            )))
            builder.addEndElement()
        }
        builder.addEndElement()
        builder.endDocument()
        return builder.result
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

    private fun attributeInfo(name: QName, value: String, location: net.sf.saxon.s9api.Location? = null): AttributeInfo {
        return AttributeInfo(fqName(name), BuiltInAtomicType.UNTYPED_ATOMIC, value, location, ReceiverOption.NONE)
    }

    private fun fqName(name: QName): FingerprintedQName = FingerprintedQName(name.prefix, name.namespaceUri, name.localName)

    private fun validate(doc: XdmValue): List<XdmNode> {
        val validator = SchematronImpl(testConfig)
        return validator.test(doc, schematron!!, null, emptyMap(), emptyMap())
    }

    private fun loadTest(root: XdmNode) {
        if (root.getAttributeValue(CODE) != null) {
            for (code in root.getAttributeValue(CODE)!!.trim().split("\\s+".toRegex())) {
                errorCodes.add(QName(code, root))
            }
        }

        if (root.getAttributeValue(FEATURES) != null) {
            for (feature in root.getAttributeValue(FEATURES)!!.trim().split("\\s+".toRegex())) {
                features.add(feature)
            }
        }

        if (root.getAttributeValue(SERIALIZED) != null) {
            val value = root.getAttributeValue(SERIALIZED)!!.trim()
            serialized = (value == "true" || value == "1" || value == "yes");
        }

        expected = root.getAttributeValue(EXPECTED)

        for (node in root.axisIterator(Axis.CHILD)) {
            if (node.nodeKind == XdmNodeKind.ELEMENT) {
                when (node.nodeName) {
                    NsT.info -> Unit
                    NsT.description -> Unit
                    NsT.pipeline -> loadPipeline(node)
                    NsT.input -> loadInput(node)
                    NsT.schematron -> loadSchematron(node)
                    NsT.option -> loadOption(node)
                    NsT.fileEnvironment -> loadFileEnvironment(node)
                    NsT.catalog -> loadCatalog(node)
                    else -> println("${testFile}: unexpected element: ${node.nodeName}")
                }
            }
        }
    }

    private fun loadPipeline(pipeline: XdmNode) {
        val xml = if (pipeline.getAttributeValue(SRC) != null) {
            val builder = testConfig.processor.newDocumentBuilder()
            builder.isLineNumbering = xmlCalabash.config.lineNumbering
            val fn = pipeline.baseURI.resolve(pipeline.getAttributeValue(SRC))
            val xml = builder.build(SAXSource(InputSource(fn.toString())))
            rootElement(xml)
        } else {
            rootElementDocument(pipeline)
        }

        if (pipeline.getAttributeValue(ARGUMENTS) != null) {
            val args = pipeline.getAttributeValue(ARGUMENTS).split("\\s+".toRegex())
            for (arg in args) {
                pipelineArguments.add(URLDecoder.decode(arg, "UTF-8"))
            }
        }

        pipelineXml = xml
    }

    private fun loadInput(input: XdmNode) {
        val port = input.getAttributeValue(PORT) ?: throw RuntimeException("No port on input?")
        if (!inputs.containsKey(port)) {
            inputs[port] = mutableListOf()
        }

        val excludeNamespaces = mutableSetOf<NamespaceUri>()
        val documents = mutableListOf<XdmNode>()
        if (input.getAttributeValue(SRC) != null) {
            val builder = testConfig.processor.newDocumentBuilder()
            builder.isLineNumbering = xmlCalabash.config.lineNumbering
            val fn = input.baseURI.resolve(input.getAttributeValue(SRC))
            val xml = builder.build(SAXSource(InputSource(fn.toString())))
            documents.add(xml)
        } else {
            excludeNamespaces.add(NsT.namespace)
            for (node in input.axisIterator(Axis.CHILD)) {
                if (node.nodeKind == XdmNodeKind.ELEMENT) {
                    documents.add(node)
                }
            }
        }

        for (doc in documents) {
            val builder = SaxonTreeBuilder(testConfig)
            builder.excludeNamespaces(excludeNamespaces)
            builder.startDocument(doc.baseURI)
            builder.addSubtree(doc)
            builder.endDocument()
            inputs[port]!!.add(builder.result)
        }
    }

    private fun loadOption(option: XdmNode) {
        val localConfig = pipelineBuilder.stepConfig.copy()
        localConfig.updateWith(option)
        localConfig.updateWith("xs", NsXs.namespace)

        val name = option.getAttributeValue(Ns.name) ?: throw RuntimeException("No name on option?")
        val qname = localConfig.typeUtils.parseQName(name)
        val static = option.getAttributeValue(Ns.static) == "true"
        val asType = option.getAttributeValue(Ns.asType)

        val select = option.getAttributeValue(SELECT)

        if (select == null) {
            if (static) {
                staticOptions[qname] = XProcDocument.ofXml(rootElement(option), localConfig)
            } else {
                options[qname] = XProcDocument.ofXml(rootElement(option), localConfig)
            }
            return
        }

        val compiler = localConfig.newXPathCompiler()
        for (oname in options.keys) {
            compiler.declareVariable(oname)
        }

        val selector = compiler.compile(select).load()
        for ((oname, value) in options) {
            selector.setVariable(oname, value.value)
        }

        var result = selector.evaluate()

        if (asType != null) {
            val seqtype = localConfig.typeUtils.parseSequenceType(asType)

            val uncheckedExpr = ExpressionTool.make(select, compiler.underlyingStaticContext, 0, Token.EOF, null)
            val checker = localConfig.saxonConfig.configuration.getTypeChecker(false)

            val role =
                Supplier<RoleDiagnostic> {
                    RoleDiagnostic(
                        RoleDiagnostic.VARIABLE,
                        qname.eqName,
                        0,
                        "XXXX0000"
                    )
                }
            val visitor = ExpressionVisitor.make(compiler.underlyingStaticContext)
            checker.staticTypeCheck(uncheckedExpr, seqtype.underlyingSequenceType, role, visitor)

            result = localConfig.typeUtils.checkType(result, seqtype, emptyList(), role)
        }

        val doc = XProcDocument.ofJson(result, localConfig)
        if (static) {
            staticOptions[qname] = doc
        } else {
            options[qname] = doc
        }
    }

    private fun loadSchematron(schema: XdmNode) {
        val xml = if (schema.getAttributeValue(SRC) != null) {
            val builder = testConfig.processor.newDocumentBuilder()
            builder.isLineNumbering = xmlCalabash.config.lineNumbering
            val fn = schema.baseURI.resolve(schema.getAttributeValue(SRC))
            val xml = builder.build(SAXSource(InputSource(fn.toString())))
            rootElement(xml)
        } else {
            rootElement(schema)
        }

        schematron = xml
    }

    private fun loadCatalog(catalog: XdmNode) {
        val xml = if (catalog.getAttributeValue(SRC) != null) {
            val builder = testConfig.processor.newDocumentBuilder()
            builder.isLineNumbering = xmlCalabash.config.lineNumbering
            val fn = catalog.baseURI.resolve(catalog.getAttributeValue(SRC))
            val xml = builder.build(SAXSource(InputSource(fn.toString())))
            rootElement(xml, true).toString()
        } else {
            rootElement(catalog, true).toString()
        }

        catalogs.add(xml)
    }

    private fun loadFileEnvironment(node: XdmNode) {
        val xml = if (node.getAttributeValue(SRC) != null) {
            val builder = testConfig.processor.newDocumentBuilder()
            builder.isLineNumbering = xmlCalabash.config.lineNumbering
            val fn = node.baseURI.resolve(node.getAttributeValue(SRC))
            val xml = builder.build(SAXSource(InputSource(fn.toString())))
            rootElement(xml)
        } else {
            node
        }

        val properties = mutableListOf<TestFileProperties>()
        for (child in xml.axisIterator(Axis.CHILD)) {
            if (child.nodeKind == XdmNodeKind.ELEMENT) {
                val props = when (child.nodeName) {
                    NsT.file -> loadFile(child)
                    NsT.folder -> loadFolder(child)
                    else -> {
                        println("${testFile}: unexpected in file-environment: ${child}")
                        null
                    }
                }
                if (props != null) {
                    properties.add(props)
                }
            }
        }
        fileEnvironment = FileEnvironment(properties)
    }

    private fun loadFolder(node: XdmNode): TestFolder? {
        val path = node.getAttributeValue(PATH) ?: return null
        val modified = testDate(node.getAttributeValue(LAST_MODIFIED))
        val readable = testBoolean(node.getAttributeValue(READABLE))
        val writable = testBoolean(node.getAttributeValue(WRITABLE))
        val hidden = testBoolean(node.getAttributeValue(HIDDEN))
        return TestFolder(path, modified, readable, writable, hidden)
    }

    private fun loadFile(node: XdmNode): TestFile? {
        val folder = loadFolder(node) ?: return null
        val executable = testBoolean(node.getAttributeValue(EXECUTABLE))
        val encoding = node.getAttributeValue(ENCODING) ?: "UTF-8"
        var content: String? = null
        for (child in node.axisIterator(Axis.CHILD)) {
            when (child.nodeKind) {
                XdmNodeKind.ELEMENT -> {
                    if (child.nodeName == NsT.filetestContent) {
                        if (content != null) {
                            println("${testFile}: more than one content element?")
                        }
                        content = child.stringValue
                    }
                }
                XdmNodeKind.TEXT -> {
                    if (content != null) {
                        println("${testFile}: more than one content string?")
                    }
                    content = child.stringValue
                }
                else -> println("Unexpected content type in t:file...")
            }
        }
        return TestFile(folder.path, folder.lastModified,
            folder.readable, folder.writable, folder.hidden, executable,
            encoding, content)
    }

    private fun testBoolean(value: String?): Boolean? {
        if (value == null) {
            return null
        }
        return value == "true"
    }

    private fun testDate(value: String?): Date? {
        if (value == null) {
            return null
        }

        val formatter = DateTimeFormatter.ISO_DATE_TIME
        val accessor = formatter.parse(value)
        return Date.from(Instant.from(accessor))
    }

    private fun rootElement(parent: XdmNode, setXmlBase: Boolean? = false): XdmNode {
        var elem: XdmNode? = null
        for (node in parent.axisIterator(Axis.CHILD)) {
            if (node.nodeKind == XdmNodeKind.ELEMENT) {
                if (elem == null) {
                    elem = node
                } else {
                    println("${testFile}: expected a single element child, found extra ${node.nodeName}")
                }
            }
        }
        if (elem == null) {
            throw RuntimeException("Configuration error: failed to find element in ${parent.nodeName}")
        }

        elem = S9Api.adjustBaseUri(elem, parent.baseURI, setXmlBase)

        return elem
    }

    private fun rootElementDocument(parent: XdmNode): XdmNode {
        val elem = rootElement(parent)
        val builder = SaxonTreeBuilder(testConfig)
        builder.excludeNamespaces(setOf(NsT.namespace))
        builder.startDocument(elem.baseURI)
        try {
            builder.addSubtree(elem)
        } catch (ex: IllegalStateException) {
            // There are some tests in the test suite that can't be interpreted.
            // Just return them now, unfiltered, and assume the exception will
            // be caught later in the right place.
            return elem
        }
        builder.endDocument()
        return rootElement(builder.result)
    }

    override fun toString(): String {
        return testFile.toString()
    }

    private fun setupFileEnvironment(fileEnvironment: FileEnvironment) {
        val dir = File(testFile.parent).parent
        val folder = File(dir, "testfolder")
        recursiveRemove(folder)

        folder.mkdirs()
        for (prop in fileEnvironment.properties) {
            setupFileProperties(folder, prop)
        }
    }

    private fun setupFileProperties(folder: File, prop: TestFileProperties) {
        when (prop) {
            is TestFolder -> setupFolder(folder, prop)
            is TestFile -> setupFile(folder, prop)
            else -> Unit
        }
    }

    private fun setupFolder(root: File, prop: TestFolder) {
        val folder = File(root, prop.path)
        folder.mkdirs()
        setFileProperties(folder, prop)
    }

    private fun setupFile(folder: File, prop: TestFile) {
        val content = prop.content ?: ""
        val file = File(folder, prop.path)
        val parent = File(file.parent)
        parent.mkdirs()
        val stream = PrintStream(FileOutputStream(file),true, Charset.forName(prop.encoding))
        stream.print(content)
        stream.close()
        setFileProperties(file, prop)
    }

    private fun setFileProperties(inputFile: File, prop: TestFileProperties) {
        // Dealing with hidden files is a bit of a hack.
        var file = inputFile
        if (prop.hidden == true) {
            val path = file.toPath()
            if (isWindows) {
                Files.setAttribute(path, "dos:hidden", true)
            } else {
                // This is what "hidden" means on Linux/Mac filesystems.
                if (!file.name.startsWith(".")) {
                    file = File(file.parent, ".${file.name}")
                    inputFile.renameTo(file)
                }
            }
        }

        if (prop.lastModified != null) {
            val ft = FileTime.from(prop.lastModified.toInstant())
            Files.setLastModifiedTime(file.toPath(), ft)
        }

        try {
            val posix = mutableSetOf<PosixFilePermission>()
            if (file.isDirectory || prop.executable == true) {
                posix.add(PosixFilePermission.OWNER_EXECUTE)
            }
            if (prop.readable != false) {
                posix.add(PosixFilePermission.OWNER_READ)
            }
            if (prop.writable != false) {
                posix.add(PosixFilePermission.OWNER_WRITE)
            }

            Files.setPosixFilePermissions(file.toPath(), posix)
        } catch (_: UnsupportedOperationException) {
            if (prop.writable == false) {
                if (file.isDirectory) {
                    requiresUnwritableDirectory = true
                }
                Files.setAttribute(file.toPath(), "dos:readonly", true)
            }
            if (prop.readable == false) {
                requiresUnreadableFiles = true
            }
        }
    }

    private fun teardownFileEnvironment() {
        val dir = File(testFile.parent).parent
        val folder = File(dir, "testfolder")
        recursiveRemove(folder)
        folder.mkdirs()
    }

    private fun recursiveRemove(dir: File) {
        if (!dir.exists()) {
            return
        }

        try {
            val perms = PosixFilePermissions.fromString("rwxr--r--")
            Files.setPosixFilePermissions(dir.toPath(), perms)
        } catch (ex: UnsupportedOperationException) {
            dir.setReadable(true)
            dir.setWritable(true)
        }

        if (dir.isDirectory) {
            val files = dir.listFiles()
            if (files != null) {
                for (file in files) {
                    recursiveRemove(file)
                }
            } else {
                println("WAT? Null? " + dir.absoluteFile)
            }
        }

        dir.delete()
    }

    inner class FileEnvironment(val properties: List<TestFileProperties>)

    abstract inner class TestFileProperties(val path: String, val lastModified: Date? = null,
        val readable: Boolean? = null, val writable: Boolean? = null, val hidden: Boolean? = null, val executable: Boolean? = null) {
    }

    inner class TestFolder(path: String, lastModified: Date? = null,
                           readable: Boolean? = null, writable: Boolean? = null, hidden: Boolean?): TestFileProperties(path, lastModified, readable, writable, hidden)

    inner class TestFile(path: String, lastModified: Date? = null,
                         readable: Boolean? = null, writable: Boolean? = null, hidden: Boolean?, executable: Boolean?,
                         val encoding: String? = "UTF-8",
                         val content: String? = null): TestFileProperties(path, lastModified, readable, writable, hidden, executable)

}