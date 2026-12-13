package com.rokid.context.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TemperatureSupportTest {
    private fun err(param: String?, code: String?, msg: String = "m") =
        """{"error":{"message":"$msg"${if (param != null) ",\"param\":\"$param\"" else ""}${if (code != null) ",\"code\":\"$code\"" else ""}}}"""

    @Test fun onlyAStructuredTemperatureRejectionOnA400Counts() {
        assertTrue(TemperatureSupport.isRejection(400, err("temperature", "unsupported_value")))
        assertTrue(TemperatureSupport.isRejection(400, err("temperature", "unsupported_parameter")))
        assertFalse(TemperatureSupport.isRejection(429, err("temperature", "unsupported_value")))
        assertFalse(TemperatureSupport.isRejection(400, err("response_format", "unsupported_value", "temperature unsupported")))
        assertFalse(TemperatureSupport.isRejection(400, err("temperature", "invalid_value")))
        assertFalse(TemperatureSupport.isRejection(400, err(null, null, "Unsupported value: 'temperature' does not support 0.2")))
        assertFalse(TemperatureSupport.isRejection(400, "not json at all"))
        assertFalse(TemperatureSupport.isRejection(400, ""))
        assertFalse(TemperatureSupport.isRejection(400, """{"error":"temperature unsupported_value"}"""))
    }

    @Test fun theKeySeparatesDeploymentsAndIgnoresATrailingSlash() {
        val a = TemperatureSupport.key("AZURE", "https://h/", "d1")
        assertTrue(a == TemperatureSupport.key("AZURE", "https://h", "d1"))
        assertFalse(a == TemperatureSupport.key("AZURE", "https://h", "d2"))
        assertFalse(TemperatureSupport.isRejected("tests|never|noted"))
    }
}
