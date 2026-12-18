package com.styly.mdmclient

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/** A narrow, non-interactive ADB client used only for package permission grants. */
internal object GrantAdb {
    private const val HOST = "127.0.0.1"
    private const val PORT = 5555
    private const val VERSION = 0x01000001
    private const val MAX_PAYLOAD = 256 * 1024
    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val STDOUT = 1
    private const val STDERR = 2
    private const val EXIT = 3
    private const val MAX_OUTPUT = 64 * 1024
    private val packageName = "[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"
    private val permission = "[A-Za-z0-9_.]+"
    private val appOp = "[A-Za-z0-9_:]+"
    private val grantCommand = Regex("pm grant --user 0 $packageName $permission")
    private val appOpCommand = Regex("appops (?:get --user 0 $packageName $appOp|set --user 0 (?:--uid )?$packageName $appOp allow)")

    internal fun supportsCommand(command: String): Boolean =
        grantCommand.matches(command) || appOpCommand.matches(command)

    /** Runs a generated permission command. This transport never answers ADB AUTH. */
    @Throws(IOException::class)
    fun run(command: String, timeoutMs: Int): String {
        require(timeoutMs in 1..120_000) { "ADB timeout must be between 1 and 120000 ms." }
        require(command.length <= 4096 && supportsCommand(command)) {
            "Only package permission grants are allowed."
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(HOST, PORT), minOf(timeoutMs, 3000))
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            fun nextPacket(): Packet = readPacket(input) {
                socket.soTimeout = remainingMillis(deadline)
            }
            val output = socket.getOutputStream()
            writePacket(output, A_CNXN, VERSION, MAX_PAYLOAD, "host::features=shell_v2,cmd\u0000".toByteArray())
            val handshake = nextPacket()
            val banner = when (handshake.command) {
                A_CNXN -> handshake.data
                A_AUTH -> throw IOException("Local ADB requires authorization. No authorization was attempted.")
                else -> throw IOException("Local ADB rejected the connection.")
            }
            if (!String(banner, StandardCharsets.UTF_8).contains("shell_v2")) {
                throw IOException("Local ADB does not support shell_v2.")
            }

            val localId = 1
            writePacket(output, A_OPEN, localId, 0, "shell,v2:$command\u0000".toByteArray(StandardCharsets.UTF_8))
            val parser = ShellV2Response()
            var remoteId = 0
            var exitCode: Int? = null
            while (exitCode == null) {
                val packet = nextPacket()
                when (packet.command) {
                    A_OKAY -> if (packet.arg1 == localId) remoteId = packet.arg0
                    A_WRTE -> if (packet.arg1 == localId) {
                        if (remoteId == 0) remoteId = packet.arg0
                        exitCode = parser.feed(packet.data)
                        writePacket(output, A_OKAY, localId, remoteId, ByteArray(0))
                    }
                    A_CLSE -> throw IOException("Local ADB closed the permission command before returning its result.")
                }
            }
            writePacket(output, A_CLSE, localId, remoteId, ByteArray(0))
            if (exitCode != 0) {
                throw IllegalArgumentException("Permission command failed (exit $exitCode): ${parser.stderr()}")
            }
            return parser.stdout()
        } catch (e: SocketTimeoutException) {
            throw IOException("Timed out running the permission command through local ADB.", e)
        } catch (e: ConnectException) {
            throw IOException("Wireless ADB is unavailable on this headset (127.0.0.1:5555).", e)
        } finally {
            try { socket.close() } catch (_: IOException) { }
        }
    }

    private fun remainingMillis(deadline: Long): Int {
        val remaining = (deadline - System.nanoTime()) / 1_000_000L
        if (remaining <= 0) throw SocketTimeoutException("ADB command deadline elapsed")
        return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
    }

    private data class Packet(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun writePacket(out: java.io.OutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff })
            .putInt(command.inv()).array()
        out.write(header)
        out.write(data)
        out.flush()
    }

    private fun readPacket(input: InputStream, beforeRead: () -> Unit): Packet {
        val headerBytes = readFully(input, 24, beforeRead)
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = header.int
        val a0 = header.int
        val a1 = header.int
        val size = header.int
        header.int
        if (header.int != cmd.inv() || size !in 0..MAX_PAYLOAD) throw IOException("Invalid local ADB packet.")
        return Packet(cmd, a0, a1, if (size == 0) ByteArray(0) else readFully(input, size, beforeRead))
    }

    private fun readFully(input: InputStream, size: Int, beforeRead: () -> Unit): ByteArray {
        val data = ByteArray(size)
        var offset = 0
        while (offset < size) {
            beforeRead()
            val count = input.read(data, offset, size - offset)
            if (count < 0) throw EOFException("Local ADB disconnected.")
            offset += count
        }
        return data
    }

    internal class ShellV2Response {
        private val stdoutBuffer = ByteArrayOutputStream()
        private val stderrBuffer = ByteArrayOutputStream()
        private val header = ByteArray(5)
        private var headerLength = 0
        private var streamId = -1
        private var remaining = 0
        private var exitCode: Int? = null

        fun stdout(): String = String(stdoutBuffer.toByteArray(), StandardCharsets.UTF_8)
        fun stderr(): String = String(stderrBuffer.toByteArray(), StandardCharsets.UTF_8).take(512)

        fun feed(data: ByteArray): Int? {
            var offset = 0
            while (offset < data.size) {
                if (streamId < 0) {
                    val count = minOf(5 - headerLength, data.size - offset)
                    System.arraycopy(data, offset, header, headerLength, count)
                    headerLength += count
                    offset += count
                    if (headerLength == 5) {
                        streamId = header[0].toInt() and 0xff
                        remaining = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        headerLength = 0
                        if (remaining < 0 || (streamId == EXIT && remaining != 1)) throw IOException("Malformed shell_v2 response.")
                        if (remaining == 0) streamId = -1
                    }
                } else {
                    val count = minOf(remaining, data.size - offset)
                    when (streamId) {
                        STDOUT -> appendBounded(stdoutBuffer, data, offset, count)
                        STDERR -> appendBounded(stderrBuffer, data, offset, count)
                        EXIT -> if (count > 0) exitCode = data[offset].toInt() and 0xff
                    }
                    remaining -= count
                    offset += count
                    if (remaining == 0) streamId = -1
                }
            }
            return exitCode
        }
    }

    private fun appendBounded(target: ByteArrayOutputStream, data: ByteArray, offset: Int, length: Int) {
        val remaining = MAX_OUTPUT - target.size()
        if (length > remaining) throw IOException("Local ADB output exceeded the verification limit.")
        target.write(data, offset, length)
    }
}
