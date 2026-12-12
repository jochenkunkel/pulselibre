package de.pulselibre.wearable.cirqa.protocol

/** COBS framing dialect used on Garmin ML values, including leading and trailing zero delimiters. */
object GarminMlCobsCodec {
    /** Decode one delimiter-stripped COBS frame, rejecting malformed code runs. */
    fun decodeFrame(encoded: ByteArray): ByteArray? {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < encoded.size) {
            val n = encoded[i++].toInt() and 0xff
            if (n == 0 || i + n - 1 > encoded.size) return null
            repeat(n - 1) { out += encoded[i++] }
            if (n != 255 && i < encoded.size) out += 0
        }
        return out.toByteArray()
    }

    fun encodeDelimited(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        out.add(0)
        var i = 0
        while (i < data.size) {
            val start = i
            while (i < data.size && data[i] != 0.toByte() && i - start < 254) i++
            val run = i - start
            out.add((run + 1).toByte())
            for (j in start until i) out.add(data[j])
            if (i < data.size && data[i] == 0.toByte()) {
                i++
                if (i == data.size) out.add(1)
            }
        }
        out.add(0)
        return out.toByteArray()
    }

    /** Decode concatenated delimiter-framed data, ignoring empty frames and delimiter padding. */
    fun decodeDelimitedStream(stream: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var i = 0
        while (i < stream.size) {
            while (i < stream.size && stream[i] == 0.toByte()) i++
            if (i >= stream.size) break
            val out = ArrayList<Byte>()
            var code = stream[i].toInt() and 0xff
            i++
            if (code == 0) continue
            var good = true
            while (code != 1) {
                val count = code - 1
                if (i + count > stream.size) {
                    good = false
                    break
                }
                for (j in 0 until count) out.add(stream[i + j])
                i += count
                if (i >= stream.size) {
                    good = false
                    break
                }
                code = stream[i].toInt() and 0xff
                i++
                if (code == 0) break
            }
            if (good && out.isNotEmpty()) frames.add(out.toByteArray())
        }
        return frames
    }
}
