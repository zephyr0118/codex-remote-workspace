package local.codex.remote

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class FilePayloadTest {
    @Test fun rawFileBlockPreservesRequestAndRejectsTruncation() {
        val request = UUID.randomUUID().toString()
        val transfer = UUID.randomUUID().toString()
        val offset = 4_294_967_300L
        val meta = Json.of("request", request, "id", transfer, "sha256", "a".repeat(64), "offset", offset)
            .toString().toByteArray()
        val prefix = byteArrayOf(0, 70, 49, (meta.size shr 8).toByte(), meta.size.toByte()) + meta
        val bytes = ByteArray(294912) { it.toByte() }
        val result = WirePayload.decode(prefix + bytes)
        assertEquals(request, result.getString("id"))
        assertEquals("result", result.getString("type"))
        val block = result.getJSONObject("result")
        assertEquals(transfer, block.getString("id"))
        assertEquals(offset, block.getLong("offset"))
        assertArrayEquals(bytes, block.get("rawBlock") as ByteArray)
        for (bad in listOf(prefix, prefix.copyOf(4), prefix + bytes + byteArrayOf(1), byteArrayOf(0,70,49,127,127,1,2))) {
            assertTrue(runCatching { WirePayload.decode(bad) }.isFailure)
        }
    }
}
