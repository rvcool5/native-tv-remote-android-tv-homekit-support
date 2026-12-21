package org.slf4j.impl

import android.util.Log
import com.homekit.tvbridge.state.BridgeState
import org.slf4j.ILoggerFactory
import org.slf4j.Logger
import org.slf4j.helpers.MarkerIgnoringBase
import org.slf4j.helpers.MessageFormatter
import java.util.concurrent.ConcurrentHashMap

class HapLoggerFactory : ILoggerFactory {
    private val loggers = ConcurrentHashMap<String, Logger>()

    override fun getLogger(name: String): Logger {
        return loggers.computeIfAbsent(name) { HapAndroidLogger(it) }
    }
}

private class HapAndroidLogger(loggerName: String) : MarkerIgnoringBase() {

    private val shortTag: String
    private val isHapRelated: Boolean

    init {
        this.name = loggerName
        val simple = loggerName.substringAfterLast('.')
        this.shortTag = simple.take(23).ifBlank { "HAP" }
        this.isHapRelated = loggerName.startsWith("io.github.hapjava") ||
            loggerName.startsWith("javax.jmdns") ||
            loggerName.startsWith("io.netty")
    }

    override fun isTraceEnabled(): Boolean = false

    override fun trace(msg: String?) {}
    override fun trace(format: String?, arg: Any?) {}
    override fun trace(format: String?, arg1: Any?, arg2: Any?) {}
    override fun trace(format: String?, vararg arguments: Any?) {}
    override fun trace(msg: String?, t: Throwable?) {}

    override fun isDebugEnabled(): Boolean = false

    override fun debug(msg: String?) {}
    override fun debug(format: String?, arg: Any?) {}
    override fun debug(format: String?, arg1: Any?, arg2: Any?) {}
    override fun debug(format: String?, vararg arguments: Any?) {}
    override fun debug(msg: String?, t: Throwable?) {}

    override fun isInfoEnabled(): Boolean = isHapRelated

    override fun info(msg: String?) {
        log(Log.INFO, "INFO", msg, null)
    }

    override fun info(format: String?, arg: Any?) {
        val formatted = MessageFormatter.format(format, arg)
        log(Log.INFO, "INFO", formatted.message, formatted.throwable)
    }

    override fun info(format: String?, arg1: Any?, arg2: Any?) {
        val formatted = MessageFormatter.format(format, arg1, arg2)
        log(Log.INFO, "INFO", formatted.message, formatted.throwable)
    }

    override fun info(format: String?, vararg arguments: Any?) {
        val formatted = MessageFormatter.arrayFormat(format, arguments)
        log(Log.INFO, "INFO", formatted.message, formatted.throwable)
    }

    override fun info(msg: String?, t: Throwable?) {
        log(Log.INFO, "INFO", msg, t)
    }

    override fun isWarnEnabled(): Boolean = true

    override fun warn(msg: String?) {
        log(Log.WARN, "WARN", msg, null)
    }

    override fun warn(format: String?, arg: Any?) {
        val formatted = MessageFormatter.format(format, arg)
        log(Log.WARN, "WARN", formatted.message, formatted.throwable)
    }

    override fun warn(format: String?, arg1: Any?, arg2: Any?) {
        val formatted = MessageFormatter.format(format, arg1, arg2)
        log(Log.WARN, "WARN", formatted.message, formatted.throwable)
    }

    override fun warn(format: String?, vararg arguments: Any?) {
        val formatted = MessageFormatter.arrayFormat(format, arguments)
        log(Log.WARN, "WARN", formatted.message, formatted.throwable)
    }

    override fun warn(msg: String?, t: Throwable?) {
        log(Log.WARN, "WARN", msg, t)
    }

    override fun isErrorEnabled(): Boolean = true

    override fun error(msg: String?) {
        log(Log.ERROR, "ERROR", msg, null)
    }

    override fun error(format: String?, arg: Any?) {
        val formatted = MessageFormatter.format(format, arg)
        log(Log.ERROR, "ERROR", formatted.message, formatted.throwable)
    }

    override fun error(format: String?, arg1: Any?, arg2: Any?) {
        val formatted = MessageFormatter.format(format, arg1, arg2)
        log(Log.ERROR, "ERROR", formatted.message, formatted.throwable)
    }

    override fun error(format: String?, vararg arguments: Any?) {
        val formatted = MessageFormatter.arrayFormat(format, arguments)
        log(Log.ERROR, "ERROR", formatted.message, formatted.throwable)
    }

    override fun error(msg: String?, t: Throwable?) {
        log(Log.ERROR, "ERROR", msg, t)
    }

    private fun log(priority: Int, level: String, message: String?, throwable: Throwable?) {
        val text = message ?: "(null)"
        if (throwable != null) {
            Log.println(priority, shortTag, "$text\n${Log.getStackTraceString(throwable)}")
        } else {
            Log.println(priority, shortTag, text)
        }

        val shouldSurfaceInUi = isHapRelated && (
            priority >= Log.WARN ||
                throwable != null ||
                name.contains("ConnectionImpl") ||
                name.contains("AccessoryHandler") ||
                name.contains("HomekitRegistry") ||
                name.contains("Pair")
            )
        if (shouldSurfaceInUi) {
            BridgeState.recordHapLog(shortTag, level, text, throwable)
        }
    }
}
