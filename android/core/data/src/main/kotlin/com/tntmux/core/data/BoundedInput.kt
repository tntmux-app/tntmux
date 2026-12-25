package com.tntmux.core.data

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The whole stream, refused as [tooLarge] past [max] bytes. (`readNBytes` needs Android 13.) */
fun InputStream.readBounded(
    max: Int,
    tooLarge: String,
): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        require(total <= max) { tooLarge }
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}
