package com.xmlcalabash.test

import com.xmlcalabash.XmlCalabashBuilder
import com.xmlcalabash.api.Monitor
import com.xmlcalabash.datamodel.AtomicExpressionStepInstruction
import com.xmlcalabash.datamodel.CompileEnvironment
import com.xmlcalabash.datamodel.Location
import com.xmlcalabash.datamodel.XProcExpression
import com.xmlcalabash.documents.DocumentProperties
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.exceptions.XProcException
import com.xmlcalabash.io.MediaType
import com.xmlcalabash.namespace.Ns
import com.xmlcalabash.runtime.LazyValue
import com.xmlcalabash.runtime.ProcessMatch
import com.xmlcalabash.runtime.ProcessMatchingNodes
import com.xmlcalabash.runtime.RuntimeEnvironment
import com.xmlcalabash.runtime.XProcStepConfiguration
import com.xmlcalabash.runtime.api.Receiver
import com.xmlcalabash.runtime.parameters.ExpressionStepParameters
import com.xmlcalabash.runtime.parameters.RuntimeStepParameters
import com.xmlcalabash.runtime.steps.AbstractStep
import com.xmlcalabash.runtime.steps.AtomicStep
import com.xmlcalabash.runtime.steps.Consumer
import com.xmlcalabash.steps.AbstractAtomicStep
import com.xmlcalabash.steps.AddAttributeStep
import com.xmlcalabash.steps.InsertStep
import com.xmlcalabash.steps.XsltStep
import com.xmlcalabash.steps.internal.ExpressionStep
import net.sf.saxon.s9api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.transform.stream.StreamSource

class OutputLifetimeTest {
    private class Fixture {
        val calabash = XmlCalabashBuilder().build()
        val config = XProcStepConfiguration(calabash.saxonConfiguration, calabash.newXProcParser().builder.stepConfig,
            RuntimeEnvironment("output-lifetime-test", CompileEnvironment("", calabash)))
        val location = Location(URI("https://example.test/pipeline.xpl"), 7, 3)
        val outputs = mutableListOf<Pair<String, XProcDocument>>()
        var onOutput: (String, XProcDocument) -> Unit = { _, _ -> }
        val receiver = object : Receiver {
            override fun output(port: String, document: XProcDocument) {
                outputs.add(Pair(port, document)) // Read only after the producer returns.
                onOutput(port, document)
            }
        }

        init { config.updateWith(location) }

        fun setup(step: AbstractAtomicStep, name: String) {
            step.setup(config, receiver, RuntimeStepParameters(QName("http://www.w3.org/ns/xproc", name),
                3.0, "test", location, emptyMap(), emptyMap(), emptyMap()))
        }

        fun parse(xml: String): XdmNode {
            val source = StreamSource(StringReader(xml))
            source.systemId = "https://example.test/input.xml"
            return config.processor.newDocumentBuilder().build(source)
        }

        fun doc(xml: String): XProcDocument {
            val props = DocumentProperties()
            props[QName("urn:test", "marker")] = "kept"
            props.setSerialization(XdmMap().put(XdmAtomicValue(QName("indent")), XdmAtomicValue(false)))
            return XProcDocument.ofXml(parse(xml), config, MediaType.XML, props)
        }

        fun option(step: AbstractAtomicStep, name: QName, value: XdmValue) {
            step.option(name, LazyValue(XProcDocument.ofValue(value, config), config))
        }

        fun xslt(step: XsltStep, body: String, input: String = "<doc><item xml:id='i1'>A</item></doc>",
                 output: String = "<xsl:output method='xml' indent='no'/>", version: String = "3.0") {
            step.reset()
            for (name in listOf(Ns.globalContextItem, Ns.initialMode, Ns.templateName, Ns.outputBaseUri)) {
                option(step, name, XdmEmptySequence.getInstance())
            }
            option(step, Ns.version, XdmAtomicValue(version))
            step.input("source", doc(input))
            step.input("stylesheet", doc("""<xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="$version">$output<xsl:template match="/">$body</xsl:template></xsl:stylesheet>"""))
        }

        fun assertXml(xml: String, document: XProcDocument) {
            assertTrue(config.typeUtils.xpathDeepEqual(parse(xml), document.value), document.value.toString())
            val out = ByteArrayOutputStream()
            document.serialize(out)
            assertTrue(out.size() > 0)
        }
    }

    private fun destination(step: XsltStep): Any? {
        val field = XsltStep::class.java.getDeclaredField("primaryDestination")
        field.isAccessible = true
        return field.get(step)
    }

    @ParameterizedTest
    @ValueSource(strings = ["2.0", "3.0"])
    fun completedXsltReleasesDestinationAndContextWhileOutputSurvives(version: String) {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, "<result xmlns:t='urn:test'><xsl:copy-of select='doc/item'/></result>", version = version)
        f.onOutput = { _, _ -> assertNotNull(destination(step)) }
        step.run()
        assertNull(destination(step), "Completed XSLT must release its output builder")
        assertTrue(step.sources.isEmpty())
        assertNull(step.globalContextItem)
        val first = f.outputs.single().second
        f.xslt(step, "<other>B</other>", version = version)
        step.run()
        step.reset()
        f.assertXml("<result xmlns:t='urn:test'><item xml:id='i1'>A</item></result>", first)
        assertEquals(URI("https://example.test/input.xml"), first.baseURI)
        assertTrue(first.properties.has(Ns.serialization))
    }

    @Test
    fun delayedRawAndSecondaryResultsSurviveReuse() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, """<xsl:sequence select="map{'value': string(doc/item)}"/><xsl:result-document href="side.xml" method="xml"><side xml:id="side">S</side></xsl:result-document>""",
            output = "<xsl:output method='json' build-tree='no'/>")
        step.run()
        assertNull(destination(step))
        val primary = f.outputs.single { it.first == "result" }.second
        val secondary = f.outputs.single { it.first == "secondary" }.second
        f.xslt(step, "<other>B</other>")
        step.run()
        step.reset()
        assertEquals("A", (primary.value as XdmMap).get(XdmAtomicValue("value")).toString())
        f.assertXml("<side xml:id='side'>S</side>", secondary)
        assertEquals(URI("https://example.test/side.xml"), secondary.baseURI)
    }

    @Test
    fun receiverFailureReleasesXsltStateWithoutChangingFailure() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        for (failure in listOf(RuntimeException("receiver"), AssertionError("receiver"))) {
            f.xslt(step, "<result>A</result>")
            f.onOutput = { _, _ -> throw failure }
            assertSame(failure, assertThrows(Throwable::class.java) { step.run() })
            assertNull(destination(step))
            assertTrue(step.sources.isEmpty())
            assertNull(step.globalContextItem)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun completedTreeEditsReleaseMatchersAndPreserveDelayedOutputs(addAttribute: Boolean) {
        val f = Fixture()
        val step = if (addAttribute) AddAttributeStep() else InsertStep()
        f.setup(step, if (addAttribute) "add-attribute" else "insert")
        step.input("source", f.doc("<doc><item>A</item></doc>"))
        f.option(step, Ns.match, XdmAtomicValue("item"))
        if (addAttribute) {
            f.option(step, Ns.attributeName, XdmAtomicValue(QName("t", "urn:test", "flag")))
            f.option(step, Ns.attributeValue, XdmAtomicValue("yes"))
        } else {
            step.input("insertion", f.doc("<added>B</added>"))
            f.option(step, Ns.position, XdmAtomicValue("last-child"))
        }
        step.run()
        assertNull(if (step is AddAttributeStep) step._matcher else (step as InsertStep)._matcher)
        step.reset()
        val output = f.outputs.single().second
        f.assertXml(if (addAttribute) "<doc><item xmlns:t='urn:test' t:flag='yes'>A</item></doc>"
            else "<doc><item>A<added>B</added></item></doc>", output)
        assertEquals("kept", output.properties.getString(QName("urn:test", "marker")))
    }

    @Test
    fun unevaluatedExpressionUsesItsOwnInvocationAfterResetAndReuse() {
        val f = Fixture()
        val expression = XProcExpression.variableInitializer(f.config, QName("delayed"), ".")
        val instruction = AtomicExpressionStepInstruction(f.calabash.newPipelineBuilder().newDeclareStep(), QName("delayed"), expression)
        val params = ExpressionStepParameters("delayed", 3.0, f.location, emptyMap(), emptyMap(), emptyMap(), instruction)
        val step = ExpressionStep(params)
        step.setup(f.config, f.receiver, params)
        step.input("source", f.doc("<doc>A</doc>"))
        step.run()
        assertNull(expression.contextItem, "Graph expression must not own an invocation's context")
        step.reset()
        step.input("source", f.doc("<doc>B</doc>"))
        step.run()
        step.reset()
        f.assertXml("<doc>A</doc>", f.outputs[0].second)
        f.assertXml("<doc>B</doc>", f.outputs[1].second)
        assertEquals("kept", f.outputs[0].second.properties.getString(QName("urn:test", "marker")))
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 12])
    fun completedCopyChainDoesNotRetainEarlierTrees(count: Int) {
        val f = Fixture()
        val copies = (1..count).joinToString("\n") { hop -> """
            <p:xslt name="copy$hop">
              <p:with-input port="stylesheet">
                <xsl:stylesheet version="3.0">
                  <xsl:mode on-no-match="shallow-copy"/>
                  <xsl:template match="/*"><xsl:copy><xsl:attribute name="hop" select="$hop"/>
                    <xsl:apply-templates select="@* except @hop, node()"/>
                  </xsl:copy></xsl:template>
                </xsl:stylesheet>
              </p:with-input>
            </p:xslt>
        """ }
        val pipeline = f.calabash.newXProcParser().parse(f.parse("""
            <p:declare-step xmlns:p="http://www.w3.org/ns/xproc" xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <p:input port="source"/><p:output port="result"/>
              $copies
              <p:identity name="barrier"/>
            </p:declare-step>
        """)).runtime().executable()
        pipeline.receiver = f.receiver
        val completed = mutableListOf<AtomicStep>()
        val trees = mutableListOf<WeakReference<Any>>()
        pipeline.config.environment.monitors.add(object : Monitor {
            override fun startStep(step: AbstractStep) {
                if (step.name == "barrier") {
                    assertEquals(count, completed.count { it.implementation is XsltStep })
                    val retainedDestinations = completed.map { it.implementation }.filterIsInstance<XsltStep>()
                        .count { destination(it) != null }
                    val retainedInputs = completed.sumOf { (it.implementation as AbstractAtomicStep).queues.values.sumOf { it.size } }
                    println("Completed copies=$count retained destinations=$retainedDestinations retained input documents=$retainedInputs")
                    for (producer in completed) {
                        val implementation = producer.implementation as AbstractAtomicStep
                        assertTrue(implementation.queues.values.all { it.isEmpty() }, "Completed input queues: $producer")
                        assertTrue(implementation.options.isEmpty(), "Completed options: $producer")
                        assertTrue(producer.contextDocuments.isEmpty())
                        if (implementation is XsltStep) {
                            assertNull(destination(implementation))
                            assertTrue(implementation.sources.isEmpty())
                        }
                    }
                }
            }
            override fun endStep(step: AbstractStep) { if (step is AtomicStep) completed.add(step) }
            override fun abortStep(step: AbstractStep, ex: Exception) = Unit
            override fun sendDocument(from: Pair<AbstractStep, String>, to: Pair<Consumer, String>, document: XProcDocument): XProcDocument {
                if (from.first is AtomicStep && (from.first as AtomicStep).implementation is XsltStep && from.second == "result") {
                    trees.add(WeakReference((document.value as XdmNode).underlyingNode.treeInfo))
                }
                return document
            }
        })
        val rows = (1..32768).joinToString("") { "<row id='$it' kind='public'>synthetic</row>" }
        pipeline.input("source", f.doc("<doc>$rows</doc>"))
        pipeline.run()
        assertEquals(count, trees.size)
        for (attempt in 1..40) {
            if (trees.dropLast(1).all { it.get() == null }) break
            System.gc()
            Thread.sleep(25)
        }
        assertTrue(trees.dropLast(1).all { it.get() == null }, "Earlier copy trees must be collectible while the pipeline and completed steps remain alive")
        assertNotNull(trees.last().get(), "Delayed final output must keep its own tree")
        val result = f.outputs.single().second
        val selector = f.config.newXPathCompiler().compile("concat(/*/@hop, ':', count(/*/row), ':', string(/*/row[1]))").load()
        selector.contextItem = result.value as XdmNode
        assertEquals("$count:32768:synthetic", selector.evaluate().toString())
        assertEquals(count, completed.count { it.implementation is XsltStep })
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun dependentOptionsAndLazyValuesSurviveRepeatedChooseAndLoops(viewport: Boolean) {
        val f = Fixture()
        val loop = if (viewport) "viewport match='item'" else "for-each"
        val close = if (viewport) "viewport" else "for-each"
        val pipeline = f.calabash.newXProcParser().parse(f.parse("""
            <p:declare-step xmlns:p="http://www.w3.org/ns/xproc" xmlns:t="urn:test" version="3.0">
              <p:input port="source" sequence="true"/><p:output port="result" sequence="true"/>
              <p:option name="a" select="'A'"/>
              <p:option name="b" select="concat(${'$'}a, 'B')"/>
              <p:option name="unused" select="error(QName('urn:test', 'UNUSED'))"/>
              <p:$loop>
                <p:add-attribute match="item" attribute-name="flag" attribute-value="{${'$'}b}"/>
                <p:variable name="delayed" select="."/>
                <p:choose>
                  <p:when test="exists(${'$'}delayed/item[@flag = 'AB'])">
                    <p:identity><p:with-input select="${'$'}delayed"/></p:identity>
                  </p:when>
                  <p:otherwise><p:error code="t:WRONG-BRANCH"/></p:otherwise>
                </p:choose>
              </p:$close>
            </p:declare-step>
        """)).runtime().executable()
        pipeline.receiver = f.receiver
        val inputs = if (viewport) listOf("<doc><item>A</item><item>B</item></doc>") else listOf("<item>A</item>", "<item>B</item>")
        for (input in inputs) pipeline.input("source", f.doc(input))
        pipeline.run()
        val expected = if (viewport) listOf("<doc><item flag='AB'>A</item><item flag='AB'>B</item></doc>")
            else listOf("<item flag='AB'>A</item>", "<item flag='AB'>B</item>")
        assertEquals(expected.size, f.outputs.size)
        pipeline.reset()
        expected.zip(f.outputs).forEach { (xml, output) -> f.assertXml(xml, output.second) }
    }

    @Test
    fun cancellationReleasesXsltOnlyAfterTheCallbackUnwinds() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, "<result>A</result>")
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = InterruptedException("owned cancellation")
        val thrown = AtomicReference<Throwable>()
        f.onOutput = { _, _ ->
            entered.countDown()
            try { release.await() } catch (_: InterruptedException) {
                interrupted.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
                throw failure
            }
        }
        val worker = Thread { try { step.run() } catch (ex: Throwable) { thrown.set(ex) } }
        worker.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val active = destination(step)
            assertNotNull(active)
            step.abort()
            worker.interrupt()
            assertTrue(interrupted.await(10, TimeUnit.SECONDS))
            assertSame(active, destination(step))
        } finally {
            release.countDown()
            worker.join(10000)
        }
        assertFalse(worker.isAlive)
        assertSame(failure, thrown.get())
        assertNull(destination(step))
        assertTrue(step.sources.isEmpty())
        f.assertXml("<result>A</result>", f.outputs.single().second)
    }

    @Test
    fun reentrantOutputKeepsOuterSecondaryDocuments() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, "<outer>A</outer><xsl:result-document href='side.xml'><side>S</side></xsl:result-document>")
        f.onOutput = { port, _ ->
            if (port == "result") {
                f.onOutput = { _, _ -> }
                f.xslt(step, "<inner>B</inner>")
                step.run()
            }
        }
        step.run()
        assertNull(destination(step))
        assertEquals(listOf("result", "result", "secondary"), f.outputs.map { it.first })
        listOf("<outer>A</outer>", "<inner>B</inner>", "<side>S</side>").zip(f.outputs).forEach { (xml, output) ->
            f.assertXml(xml, output.second)
        }
    }

    @Test
    fun terminatingTransformationReleasesStateAndKeepsItsError() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, "<xsl:message terminate='yes'>authored termination</xsl:message>")
        val failure = assertThrows(XProcException::class.java) { step.run() }
        assertEquals(QName("http://www.w3.org/ns/xproc-error", "XC0096"), failure.error.code)
        assertTrue(failure.error.toString().contains("authored termination"))
        assertNull(destination(step))
        assertTrue(step.sources.isEmpty())
        assertNull(step.globalContextItem)
        assertTrue(f.outputs.isEmpty())
        f.xslt(step, "<reused>B</reused>")
        step.run()
        f.assertXml("<reused>B</reused>", f.outputs.single().second)
    }

    @Test
    fun delayedExpressionErrorKeepsItsCodeAndLocationAfterReuse() {
        val f = Fixture()
        val expression = XProcExpression.variableInitializer(f.config, QName("delayed"),
            "error(QName('urn:test', 'LATE'), string(.))")
        val instruction = AtomicExpressionStepInstruction(f.calabash.newPipelineBuilder().newDeclareStep(), QName("delayed"), expression)
        val params = ExpressionStepParameters("delayed", 3.0, f.location, emptyMap(), emptyMap(), emptyMap(), instruction)
        val step = ExpressionStep(params)
        step.setup(f.config, f.receiver, params)
        for (text in listOf("A", "B")) {
            step.reset()
            step.input("source", f.doc("<doc>$text</doc>"))
            step.run()
        }
        step.reset()
        for ((text, output) in listOf("A", "B").zip(f.outputs)) {
            val error = assertThrows(SaxonApiException::class.java) { output.second.value }
            assertEquals(QName("urn:test", "LATE"), error.errorCode)
            assertEquals(text, error.message)
            assertEquals("https://example.test/pipeline.xpl", error.systemId)
            assertEquals(1, error.lineNumber)
        }
    }

    @Test
    fun rawSecondaryResultsAndCharacterMapsStayValidAfterReturn() {
        val f = Fixture()
        val step = XsltStep()
        f.setup(step, "xslt")
        f.xslt(step, """
            <result>A</result>
            <xsl:result-document href="side.json" method="json" build-tree="no"><xsl:sequence select="map{'value': 'B'}"/></xsl:result-document>
            <xsl:result-document href="empty.txt" method="text"/>
        """, output = """
            <xsl:character-map name="chars"><xsl:output-character character="A" string="mapped"/></xsl:character-map>
            <xsl:output method="xml" use-character-maps="chars" omit-xml-declaration="yes"/>
        """)
        step.run()
        step.reset()
        val primary = f.outputs.single { it.first == "result" }.second
        val serialized = ByteArrayOutputStream()
        primary.serialize(serialized)
        assertEquals("<result>mapped</result>", serialized.toString("UTF-8"))
        val json = f.outputs.single { it.first == "secondary" && it.second.baseURI.toString().endsWith("side.json") }.second
        assertEquals("B", (json.value as XdmMap).get(XdmAtomicValue("value")).toString())
        assertTrue(json.properties.has(Ns.serialization))
        val empty = f.outputs.single { it.first == "secondary" && it.second.value !is XdmMap }.second
        assertEquals("", empty.value.underlyingValue.stringValue)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun treeEditFailuresReleaseOnlyTheActiveMatcher(addAttribute: Boolean) {
        val f = Fixture()
        val step = if (addAttribute) AddAttributeStep() else InsertStep()
        f.setup(step, if (addAttribute) "add-attribute" else "insert")
        fun prepare(pattern: String) {
            step.reset()
            step.input("source", f.doc("<doc><item>A</item></doc>"))
            f.option(step, Ns.match, XdmAtomicValue(pattern))
            if (addAttribute) {
                f.option(step, Ns.attributeName, XdmAtomicValue(QName("flag")))
                f.option(step, Ns.attributeValue, XdmAtomicValue("yes"))
            } else {
                step.input("insertion", f.doc("<added>B</added>"))
                f.option(step, Ns.position, XdmAtomicValue("last-child"))
            }
        }
        fun matcher() = if (step is AddAttributeStep) step._matcher else (step as InsertStep)._matcher
        prepare("[")
        assertThrows(SaxonApiException::class.java) { step.run() }
        assertNull(matcher())
        prepare("item")
        val failure = AssertionError("receiver failed")
        f.onOutput = { _, _ -> assertNotNull(matcher()); throw failure }
        assertSame(failure, assertThrows(Throwable::class.java) { step.run() })
        assertNull(matcher())
        if (step is InsertStep) assertTrue(step.insertions.isEmpty())
        prepare("item")
        val replacement = ProcessMatch(f.config, step as ProcessMatchingNodes, emptyMap())
        f.onOutput = { _, _ ->
            if (step is AddAttributeStep) step._matcher = replacement else (step as InsertStep)._matcher = replacement
        }
        step.run()
        assertSame(replacement, matcher())
    }

    @Test
    fun separateXsltInstancesCanHoldOutputsConcurrently() {
        val fixtures = listOf(Fixture(), Fixture())
        val steps = fixtures.map { f -> XsltStep().also { f.setup(it, "xslt"); f.xslt(it, "<result>A</result>") } }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val workers = fixtures.zip(steps).map { (f, step) ->
            f.onOutput = { _, _ -> entered.countDown(); assertTrue(release.await(10, TimeUnit.SECONDS)) }
            Thread { try { step.run() } catch (ex: Throwable) { failure.set(ex) } }.also { it.start() }
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertNotNull(destination(steps[0]))
            assertNotNull(destination(steps[1]))
            assertNotSame(destination(steps[0]), destination(steps[1]))
        } finally {
            release.countDown()
            workers.forEach { it.join(10000) }
        }
        assertTrue(workers.none { it.isAlive })
        assertNull(failure.get())
        fixtures.zip(steps).forEach { (f, step) ->
            assertNull(destination(step))
            f.assertXml("<result>A</result>", f.outputs.single().second)
        }
    }

    @Test
    fun evaluatedLazyValueReleasesItsSourceContext() {
        val f = Fixture()
        val expression = XProcExpression.variableInitializer(f.config, QName("text"), "string(.)")
        val instruction = AtomicExpressionStepInstruction(f.calabash.newPipelineBuilder().newDeclareStep(), QName("text"), expression)
        val params = ExpressionStepParameters("text", 3.0, f.location, emptyMap(), emptyMap(), emptyMap(), instruction)
        val step = ExpressionStep(params)
        step.setup(f.config, f.receiver, params)
        fun produce(): WeakReference<Any> {
            val input = f.doc("<doc>A</doc>")
            val weak = WeakReference<Any>((input.value as XdmNode).underlyingNode.treeInfo)
            step.input("source", input)
            step.run()
            step.reset()
            return weak
        }
        val source = produce()
        val output = f.outputs.single().second
        assertEquals("A", output.value.underlyingValue.stringValue)
        for (attempt in 1..40) {
            if (source.get() == null) break
            System.gc()
            Thread.sleep(25)
        }
        assertNull(source.get(), "An evaluated scalar result must not retain its former source tree")
        assertEquals("A", output.value.underlyingValue.stringValue)
        assertTrue(step.queues.values.all { it.isEmpty() })
    }
}
