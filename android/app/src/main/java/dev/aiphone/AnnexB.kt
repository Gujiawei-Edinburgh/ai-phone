package dev.aiphone

import java.nio.ByteBuffer

/** Android encoders may also emit a sequence of four-byte length-prefixed NALs. */
internal fun annexB(data: ByteArray): ByteArray {
    val buffer = ByteBuffer.wrap(data)
    if (buffer.getInt(0) == 1 || buffer.getInt(0) ushr 8 == 1) return data
    while (buffer.hasRemaining()) {
        val length = buffer.int
        require(length in 1..buffer.remaining())
        buffer.putInt(buffer.position() - 4, 1)
        buffer.position(buffer.position() + length)
    }
    return data
}
