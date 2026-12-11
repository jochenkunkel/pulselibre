package de.pulselibre.wearable.cirqa.protocol

/** Pure CRC-16/ARC implementation used by Garmin GFDI frame builders and validators. */
object GarminCrc16Arc {
    fun compute(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        var crc = 0
        for (i in offset until offset + length) {
            crc = crc xor (bytes[i].toInt() and 0xff)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xffff
    }
}
