package dev.miubridge.helper

import java.util.concurrent.TimeUnit

/** Runs a program (no shell parsing) as the helper's user, with a timeout and capped output. */
internal object Exec {
    class Result(val code: Int, val out: String)
    class BinaryResult(val code: Int, val out: ByteArray, val err: String)

    private const val MAX_OUTPUT = 256 * 1024
    private const val MAX_BINARY = 16 * 1024 * 1024

    fun run(argv: List<String>, timeoutMs: Long): Result {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        process.outputStream.close()
        val buffer = java.io.ByteArrayOutputStream()
        val reader = Thread {
            val chunk = ByteArray(8192)
            process.inputStream.use { stream ->
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (buffer.size() < MAX_OUTPUT) buffer.write(chunk, 0, minOf(n, MAX_OUTPUT - buffer.size()))
                }
            }
        }.apply { start() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw HelperFailure("${argv.firstOrNull()} timed out")
        }
        reader.join(1_000)
        return Result(process.exitValue(), synchronized(buffer) { buffer.toString(Charsets.UTF_8.name()) })
    }

    /** Runs a program keeping binary stdout separate from stderr (e.g. `screencap -p`). */
    fun runBytes(argv: List<String>, timeoutMs: Long, maxBytes: Int = MAX_BINARY): BinaryResult {
        val process = ProcessBuilder(argv).redirectErrorStream(false).start()
        process.outputStream.close()
        val stdout = java.io.ByteArrayOutputStream()
        val stderr = java.io.ByteArrayOutputStream()
        val outReader = Thread {
            val chunk = ByteArray(16384)
            process.inputStream.use { stream ->
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (stdout.size() < maxBytes) stdout.write(chunk, 0, minOf(n, maxBytes - stdout.size()))
                }
            }
        }.apply { start() }
        val errReader = Thread {
            val chunk = ByteArray(2048)
            process.errorStream.use { stream ->
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (stderr.size() < 4096) stderr.write(chunk, 0, minOf(n, 4096 - stderr.size()))
                }
            }
        }.apply { start() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw HelperFailure("${argv.firstOrNull()} timed out")
        }
        outReader.join(1_000)
        errReader.join(1_000)
        return BinaryResult(process.exitValue(), stdout.toByteArray(), stderr.toString(Charsets.UTF_8.name()))
    }
}
