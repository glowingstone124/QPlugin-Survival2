package vip.qoriginal.quantumplugin.lightscan

import java.io.StringWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PackedLightTest {
    @Test
    fun `packed rows match scalar export across clipped negative coordinates and sections`() {
        val block = Array(2) { ByteArray(2048) }
        val sky = Array(2) { ByteArray(2048) }
        val packed = PackedLight(-16, block, sky)
        fun state(x: Int, y: Int, z: Int): LightScanCsv.State {
            val light = if (y in -1..1 && (x + z) % 4 == 0) 15 - x % 15 else 0
            val sun = when {
                y < -2 -> 0
                y > 2 -> 15
                else -> (x + y + z) and 15
            }
            return LightScanCsv.State("TORCH", "torch", light, light, sun)
        }
        for (y in -16..15) for (z in 0..15) for (x in 0..15) {
            val sample = state(x, y, z)
            val section = (y + 16) / 16
            val offset = ((y and 15) * 256 + z * 16 + x) / 2
            val shift = (x % 2) * 4
            fun store(data: ByteArray, value: Int) {
                data[offset] = (data[offset].toInt() or (value shl shift)).toByte()
            }
            store(block[section], sample.blockLight())
            store(sky[section], sample.skyLight())
        }
        for (bounds in listOf(ScanBounds(-16, -16, -16, -1, 15, -1), ScanBounds(-15, -5, -13, -4, 9, -2))) {
            fun export(layers: PackedLight?, lighting: Boolean): Triple<LightScanCsv.Summary, String, String> {
                val rows = StringWriter()
                val lights = StringWriter()
                val result = LightScanCsv.scanTo("world", -1, -1, 91L, bounds, { x, y, z ->
                    val sample = state(x, y, z)
                    if (!lighting && layers != null) check(sample.blockLight() > 0)
                    sample
                }, { false }, lighting, rows, lights, { _, _, _ -> }, layers)
                return Triple(result, rows.toString(), lights.toString())
            }
            for (lighting in listOf(false, true)) assertEquals(export(null, lighting), export(packed, lighting))
            assertNull(PackedLight.tryRead(Any(), bounds))
        }
    }
}
