package com.xmlcalabash.test

import com.xmlcalabash.XmlCalabashBuildConfig
import com.xmlcalabash.XmlCalabashBuilder
import com.xmlcalabash.documents.XProcDocument
import com.xmlcalabash.io.MediaType
import com.xmlcalabash.io.MimeDocumentLoader
import com.xmlcalabash.util.BufferingReceiver
import com.xmlcalabash.util.MimeOutputSequence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import javax.xml.transform.sax.SAXSource

class ForkAttributionTest {
    private val expectedProductName = "XML Calabash (Cartavelio fork)"
    private val expectedVendorName = "Cartavelio"
    private val expectedVendorUri = "https://github.com/cartavelio/xmlcalabash3"
    private val expectedVersion = "3.0.54"

    @Test
    fun buildConfigIdentifiesFork() {
        assertEquals(expectedProductName, XmlCalabashBuildConfig.PRODUCT_NAME)
        assertEquals(expectedVendorName, XmlCalabashBuildConfig.VENDOR_NAME)
        assertEquals(expectedVendorUri, XmlCalabashBuildConfig.VENDOR_URI)
        assertEquals(expectedVersion, XmlCalabashBuildConfig.VERSION)
    }

    @Test
    fun systemPropertiesReflectForkAttribution() {
        val xmlCalabash = XmlCalabashBuilder().build()
        val processor = xmlCalabash.saxonConfiguration.processor
        val pipelineXml = """
            <p:declare-step xmlns:p="http://www.w3.org/ns/xproc" version="3.0">
              <p:output port="result"/>
              <p:identity>
                <p:with-input>
                  <props>
                    <product-name>{p:system-property('p:product-name')}</product-name>
                    <product-version>{p:system-property('p:product-version')}</product-version>
                    <vendor>{p:system-property('p:vendor')}</vendor>
                    <vendor-uri>{p:system-property('p:vendor-uri')}</vendor-uri>
                  </props>
                </p:with-input>
              </p:identity>
            </p:declare-step>
        """.trimIndent()

        val input = InputSource(ByteArrayInputStream(pipelineXml.toByteArray(StandardCharsets.UTF_8)))
        input.systemId = "http://example.com/system-properties.xpl"
        val doc = processor.newDocumentBuilder().build(SAXSource(input))

        val declareStep = xmlCalabash.newXProcParser().parse(doc)
        val pipeline = declareStep.runtime().executable()
        val receiver = BufferingReceiver()
        pipeline.receiver = receiver
        pipeline.run()

        val result = receiver.outputs["result"]!!.first().value.toString()
        assertTrue(result.contains("<product-name>$expectedProductName</product-name>"), result)
        assertTrue(result.contains("<product-version>$expectedVersion</product-version>"), result)
        assertTrue(result.contains("<vendor>$expectedVendorName</vendor>"), result)
        assertTrue(result.contains("<vendor-uri>$expectedVendorUri</vendor-uri>"), result)
    }

    @Test
    fun xvrlCreatorReflectsForkAttribution() {
        val xmlCalabash = XmlCalabashBuilder().build()
        val processor = xmlCalabash.saxonConfiguration.processor
        val pipelineXml = """
            <p:declare-step xmlns:p="http://www.w3.org/ns/xproc" version="3.0">
              <p:output port="result" primary="true" pipe="result@validate"/>
              <p:output port="report" pipe="report@validate"/>
              <p:validate-with-relax-ng name="validate" assert-valid="true">
                <p:with-input port="source">
                  <doc/>
                </p:with-input>
                <p:with-input port="schema">
                  <grammar xmlns="http://relaxng.org/ns/structure/1.0">
                    <start><element name="doc"><empty/></element></start>
                  </grammar>
                </p:with-input>
              </p:validate-with-relax-ng>
            </p:declare-step>
        """.trimIndent()

        val input = InputSource(ByteArrayInputStream(pipelineXml.toByteArray(StandardCharsets.UTF_8)))
        input.systemId = "http://example.com/validate-rng.xpl"
        val doc = processor.newDocumentBuilder().build(SAXSource(input))

        val declareStep = xmlCalabash.newXProcParser().parse(doc)
        val pipeline = declareStep.runtime().executable()
        val receiver = BufferingReceiver()
        pipeline.receiver = receiver
        pipeline.run()

        val reportXml = receiver.outputs["report"]!!.first().value.toString()
        assertTrue(
            reportXml.contains("name=\"$expectedProductName\"") &&
                reportXml.contains("version=\"$expectedVersion\""),
            reportXml
        )
    }

    @Test
    fun mimeServerHeaderReflectsForkAttributionAndRoundTrips() {
        val xmlCalabash = XmlCalabashBuilder().build()
        val processor = xmlCalabash.saxonConfiguration.processor
        val input = InputSource(ByteArrayInputStream("<doc/>".toByteArray(StandardCharsets.UTF_8)))
        input.systemId = "http://example.com/doc.xml"
        val node = processor.newDocumentBuilder().build(SAXSource(input))
        val stepConfig = xmlCalabash.newPipelineBuilder().stepConfig
        val document = XProcDocument.ofXml(node, stepConfig, MediaType.XML)

        val baos = ByteArrayOutputStream()
        val mime = MimeOutputSequence(xmlCalabash, baos, false)
        mime.addDocument("result", document)
        mime.close()

        val bytes = baos.toByteArray()
        val text = String(bytes, StandardCharsets.UTF_8)
        assertTrue(
            text.startsWith("Server: $expectedProductName version $expectedVersion\r\n"),
            text
        )

        val loaded = MimeDocumentLoader(xmlCalabash).load(ByteArrayInputStream(bytes))
        assertEquals(1, loaded.size)
        assertEquals("<doc/>", loaded.first().value.toString())
    }
}
