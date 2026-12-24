package com.styly.mdmclient

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs permission commands through this headset's own ADB. Never answers an authorization request. */
internal object GrantAdb {
    private const val TIMEOUT_MS = 5000
    private const val VERSION = 0x01000001
    private const val MAX_PAYLOAD = 256 * 1024
    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val CLSE = 0x45534c43
    private const val WRTE = 0x45545257
    private const val NAME = "[A-Za-z0-9_.]+"
    private val allowedCommand = Regex(
        "pm grant --user 0 $NAME $NAME|appops get --user 0 $NAME $NAME|appops set --user 0 (--uid )?$NAME $NAME allow"
    )

    fun supportsCommand(command: String) = allowedCommand.matches(command)

    /** Returns the command's output, including errors. Callers confirm the effect themselves. */
    fun run(command: String): String {
        require(supportsCommand(command)) { "Only package permission grants are allowed" }
        Socket().use { socket ->
            try {
                socket.connect(InetSocketAddress("127.0.0.1", 5555), TIMEOUT_MS)
            } catch (e: ConnectException) {
                throw IOException("ADB over Wi-Fi is not available: TCP port 5555 is closed on this headset", e)
            }
            socket.soTimeout = TIMEOUT_MS
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            send(output, CNXN, VERSION, MAX_PAYLOAD, "host::\u0000")
            when (receive(input).command) {
                CNXN -> send(output, OPEN, 1, 0, "exec:$command 2>&1\u0000")
                AUTH -> throw IOException("ADB on this headset requires authorization")
                else -> throw IOException("ADB on this headset rejected the connection")
            }
            val result = StringBuilder()
            while (true) {
                val packet = receive(input)
                when (packet.command) {
                    WRTE -> {
                        result.append(packet.data)
                        if (result.length > MAX_PAYLOAD) throw IOException("Unexpected ADB output")
                        send(output, OKAY, 1, packet.streamId)
                    }
                    CLSE -> return result.toString()
                }
            }
        }
    }

    private class Packet(val command: Int, val streamId: Int, val data: String)

    private fun send(output: OutputStream, command: Int, arg0: Int, arg1: Int, text: String = "") {
        val data = text.toByteArray()
        output.write(ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
            .putInt(data.sumOf { it.toInt() and 0xff }).putInt(command.inv()).put(data).array())
    }

    private fun receive(input: DataInputStream): Packet {
        val header = ByteBuffer.wrap(ByteArray(24).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val size = header.getInt(12)
        if (size !in 0..MAX_PAYLOAD) throw IOException("Invalid ADB packet")
        return Packet(header.getInt(0), header.getInt(4), String(ByteArray(size).also(input::readFully)))
    }
}
