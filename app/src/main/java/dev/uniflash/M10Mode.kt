package dev.uniflash

enum class M10Mode(val label: String) {
    MASKROM("MaskROM 候选"),
    WAITING("RAM 已发送，等待新设备重新授权"),
    LOADER("Loader 候选 · 请读取芯片信息验证"),
    VERIFIED("设备检查通过"),
    PARITY_VERIFIED("设备端校验测试通过"),
    BLOCKED("高地址回读不可用"),
    UNKNOWN("未识别的设备描述符");

    companion object {
        // Both stages of the M10 20220516 loader report bcdUSB 0x0200.
        // These string indices are specific to the observed pair, not a Rockchip standard.
        fun detect(raw: ByteArray): M10Mode {
            if (raw.size < 18 || raw[0].toInt() != 18 || raw[1].toInt() != 1 ||
                !raw.copyOfRange(8, 12).contentEquals(byteArrayOf(7, 0x22, 0x0e, 0x33))
            ) return UNKNOWN
            val bcd = (raw[2].toInt() and 255) or ((raw[3].toInt() and 255) shl 8)
            val indices = raw.copyOfRange(14, 17)
            return when {
                bcd and 1 == 1 -> LOADER
                bcd != 0x0200 -> UNKNOWN
                indices.contentEquals(byteArrayOf(1, 2, 3)) -> LOADER
                indices.contentEquals(byteArrayOf(0, 0, 0)) -> MASKROM
                else -> UNKNOWN
            }
        }
    }
}
