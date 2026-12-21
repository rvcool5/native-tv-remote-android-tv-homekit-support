package org.slf4j.impl

import org.slf4j.ILoggerFactory
import org.slf4j.IMarkerFactory
import org.slf4j.helpers.BasicMDCAdapter
import org.slf4j.helpers.BasicMarkerFactory
import org.slf4j.spi.MDCAdapter
import org.slf4j.spi.SLF4JServiceProvider

/**
 * SLF4J 2.x service provider routing HAP-Java / Netty / JmDNS logs and exceptions
 * to both Android Logcat and the TV UI's LAST EVENT diagnostic panel.
 */
class HapSLF4JServiceProvider : SLF4JServiceProvider {

    private lateinit var loggerFactory: ILoggerFactory
    private lateinit var markerFactory: IMarkerFactory
    private lateinit var mdcAdapter: MDCAdapter

    override fun initialize() {
        loggerFactory = HapLoggerFactory()
        markerFactory = BasicMarkerFactory()
        mdcAdapter = BasicMDCAdapter()
    }

    override fun getLoggerFactory(): ILoggerFactory = loggerFactory

    override fun getMarkerFactory(): IMarkerFactory = markerFactory

    override fun getMDCAdapter(): MDCAdapter = mdcAdapter

    override fun getRequestedApiVersion(): String = "2.0.99"
}
