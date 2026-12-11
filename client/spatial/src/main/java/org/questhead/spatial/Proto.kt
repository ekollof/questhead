package org.questhead.spatial

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream

/** Wire protocol, see PROTOCOL.md. */
object Proto {
    const val T_HELLO = 0x10
    const val T_CONFIG = 0x01
    const val T_VIDEO = 0x02
    const val T_INPUT = 0x11
    const val T_ERROR = 0x04
    const val T_LIST_OUTPUTS = 0x20
    const val T_OUTPUTS = 0x21
    const val T_SELECT_OUTPUT = 0x22
    const val T_SPAWN_OUTPUT = 0x23
    const val T_REMOVE_OUTPUT = 0x24
    const val T_RESIZE_OUTPUT = 0x25
    const val T_CLOSE_OUTPUT = 0x26
    const val T_AUDIO = 0x30

    fun frame(type: Int, payload: ByteArray): ByteArray {
        val n = payload.size
        return ByteArray(5 + n).also {
            it[0] = type.toByte()
            it[1] = (n and 0xff).toByte()
            it[2] = ((n shr 8) and 0xff).toByte()
            it[3] = ((n shr 16) and 0xff).toByte()
            it[4] = ((n shr 24) and 0xff).toByte()
            System.arraycopy(payload, 0, it, 5, n)
        }
    }

    fun write(out: DataOutputStream, type: Int, payload: ByteArray) {
        out.write(frame(type, payload))
        out.flush()
    }

    /** Reads one message; null at end of stream. */
    fun read(input: DataInputStream): Pair<Int, ByteArray>? {
        val type = try {
            input.readUnsignedByte()
        } catch (e: Exception) {
            return null
        }
        val n = try {
            Integer.reverseBytes(input.readInt())
        } catch (e: Exception) {
            return null
        }
        if (n < 0 || n > 64 * 1024 * 1024) return null
        val payload = ByteArray(n)
        if (n > 0) {
            try {
                input.readFully(payload)
            } catch (e: Exception) {
                return null
            }
        }
        return type to payload
    }

    /** One output the server can stream. */
    data class Output(val name: String, val width: Int, val height: Int, val virtual: Boolean) {
        val aspect: Double get() = if (height > 0) width.toDouble() / height else 16.0 / 9.0
    }

    /** Live stream settings, as reported in the server's config message. */
    data class StreamInfo(
        val codec: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val audioCodec: String = "",
        val audioRate: Int = 48000,
        val audioChannels: Int = 2,
    )

    fun parseStreamInfo(json: JSONObject) = StreamInfo(
        codec = json.optString("codec", "h264"),
        width = json.optInt("width", 0),
        height = json.optInt("height", 0),
        fps = json.optInt("fps", 0),
        bitrate = json.optInt("bitrate", 0),
        audioCodec = json.optString("audioCodec", ""),
        audioRate = json.optInt("audioRate", 48000),
        audioChannels = json.optInt("audioChannels", 2),
    )

    fun parseOutputs(json: String): Pair<List<Output>, String> {
        val obj = JSONObject(json)
        val arr = obj.optJSONArray("outputs") ?: return emptyList<Output>() to ""
        val list = ArrayList<Output>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(
                Output(
                    name = o.optString("name"),
                    width = o.optInt("width"),
                    height = o.optInt("height"),
                    virtual = o.optString("kind") == "virtual",
                )
            )
        }
        return list to obj.optString("current")
    }
}
