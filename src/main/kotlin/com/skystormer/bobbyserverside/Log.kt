package com.skystormer.bobbyserverside

import org.slf4j.LoggerFactory

object Log {
    private val LOGGER = LoggerFactory.getLogger("bobbyserverside")

    fun info(message: String, vararg arguments: Any?) = LOGGER.info("[Bobby Server Side] $message", *arguments)
    fun warn(message: String, vararg arguments: Any?) = LOGGER.warn("[Bobby Server Side] $message", *arguments)
}
