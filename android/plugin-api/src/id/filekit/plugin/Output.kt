package id.filekit.plugin

import java.io.IOException
import java.io.InputStream

/**
 * Hands every line that a program prints to [onLine], until it ends or is stopped. Stopping a
 * program closes its output while this waits for the next line. That is an end like any other: in a
 * thread nobody catches the exception, and it would take the whole plugin down.
 */
fun InputStream.eachLineUntilClosed(onLine: (String) -> Unit) {
    val reader = bufferedReader()
    while (true) {
        val line = try { reader.readLine() } catch (e: IOException) { null } ?: return
        onLine(line)
    }
}
