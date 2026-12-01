package fr.dagneaud.telecommande

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Écriture minimale de messages protobuf (varint et champs de longueur). */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun int(field: Int, value: Long): ProtoWriter {
        writeVarint(out, (field shl 3).toLong())
        writeVarint(out, value)
        return this
    }

    fun int(field: Int, value: Int) = int(field, value.toLong())

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        writeVarint(out, ((field shl 3) or 2).toLong())
        writeVarint(out, value.size.toLong())
        out.write(value)
        return this
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, value: ProtoWriter) = bytes(field, value.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Message protobuf décodé : numéro de champ -> valeurs (Long ou ByteArray). */
class ProtoMessage(private val fields: Map<Int, List<Any>>) {
    fun has(field: Int) = fields.containsKey(field)
    fun long(field: Int): Long? = fields[field]?.firstOrNull() as? Long
    fun message(field: Int): ProtoMessage? = (fields[field]?.firstOrNull() as? ByteArray)?.let(::parse)
    fun string(field: Int): String? = (fields[field]?.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8)

    companion object {
        fun parse(data: ByteArray): ProtoMessage {
            val fields = HashMap<Int, MutableList<Any>>()
            var pos = 0
            fun readVarint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            while (pos < data.size) {
                val key = readVarint()
                val field = (key ushr 3).toInt()
                val value: Any? = when ((key and 7).toInt()) {
                    0 -> readVarint()
                    1 -> { pos += 8; null }
                    2 -> {
                        val len = readVarint().toInt()
                        data.copyOfRange(pos, pos + len).also { pos += len }
                    }
                    5 -> { pos += 4; null }
                    else -> throw IllegalStateException("Type protobuf inconnu")
                }
                if (value != null) fields.getOrPut(field) { mutableListOf() }.add(value)
            }
            return ProtoMessage(fields)
        }
    }
}

fun writeVarint(out: OutputStream, value: Long) {
    var v = value
    while (v and 0x7FL.inv() != 0L) {
        out.write(((v and 0x7F) or 0x80).toInt())
        v = v ushr 7
    }
    out.write(v.toInt())
}

/** Les messages circulent précédés de leur longueur, codée en varint. */
fun writeFrame(out: OutputStream, message: ProtoWriter) {
    val bytes = message.toByteArray()
    val frame = ByteArrayOutputStream()
    writeVarint(frame, bytes.size.toLong())
    frame.write(bytes)
    out.write(frame.toByteArray())
    out.flush()
}

fun readFrame(input: InputStream): ProtoMessage {
    var len = 0L
    var shift = 0
    while (true) {
        val b = input.read()
        if (b < 0) throw EOFException("Connexion fermée")
        len = len or ((b and 0x7F).toLong() shl shift)
        if (b and 0x80 == 0) break
        shift += 7
    }
    val data = ByteArray(len.toInt())
    var read = 0
    while (read < data.size) {
        val n = input.read(data, read, data.size - read)
        if (n < 0) throw EOFException("Connexion fermée")
        read += n
    }
    return ProtoMessage.parse(data)
}
