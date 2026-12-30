package io.audd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** The `warning` next to a result, and responses whose parts have an unexpected type. */
class ResponseShapeTest {

    private val warnings = mutableListOf<String>()

    private fun recognize(body: String) = decodeRecognize(200, body, null) { warnings += it }

    private fun enterprise(body: String) = decodeEnterprise(200, body, null) { warnings += it }

    @Test
    fun `the warning about a deprecated parameter reaches the hook`() {
        val warning = """"warning":{"error_code":51,"error_message":"use another one"}"""
        assertEquals("X", recognize("""{"status":"success","result":{"artist":"X"},$warning}""")?.artist)
        assertNull(recognize("""{"status":"success","result":null,$warning}"""))
        assertEquals(1, enterprise("""{"status":"success","result":[{"offset":"00:00","songs":[{"title":"T"}]}],$warning}""").size)
        assertEquals(List(3) { "use another one" }, warnings)
    }

    @Test
    fun `other warnings are not a deprecation`() {
        for (warning in listOf("""{"error_code":52,"error_message":"x"}""", """{"error_code":[51]}""", "\"text\"", "null", "[]")) {
            assertNull(recognize("""{"status":"success","result":null,"warning":$warning}"""))
        }
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `a result of another kind is no match`() {
        for (result in listOf("[]", "\"x\"", "7", "true", "null", """["T"]""", "[null]", "[[]]")) {
            assertNull(recognize("""{"status":"success","result":$result}"""), result)
        }
        for (result in listOf("{}", "\"x\"", "null", "[1,null,\"x\",[]]", """[{"songs":{}},{"songs":[1,null,"x"]}]""")) {
            assertEquals(emptyList<EnterpriseMatch>(), enterprise("""{"status":"success","result":$result}"""), result)
        }
    }

    @Test
    fun `an answer that can't be read is still an AudDException`() {
        for (body in listOf(
            """{"status":{"a":1}}""", """{"status":[]}""", "{}",
            """{"status":"error","error":{"error_code":[1],"error_message":{"a":1}},"request_api_method":[1],"result":{"artist":[],"title":{}}}""",
        )) {
            assertThrows(AudDServerException::class.java, { recognize(body) }, body)
            assertThrows(AudDServerException::class.java, { decodeSuccess(200, body, null) }, body)
        }
    }
}
