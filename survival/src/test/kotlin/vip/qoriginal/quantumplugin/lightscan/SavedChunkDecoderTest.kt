package vip.qoriginal.quantumplugin.lightscan

import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.StringTag
import net.minecraft.server.Bootstrap
import java.io.StringWriter
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SavedChunkDecoderTest {
    private val pos = RegionChunkIndex.Position(-1, 0)
    private val bounds = ScanBounds(-2, -16, 0, -1, -16, 0)

    private fun chunk(section: CompoundTag): CompoundTag {
        val palette = ListTag().apply {
            add(CompoundTag().apply { putString("Name", "minecraft:air") })
            for (lit in listOf("false", "true")) {
                add(CompoundTag().apply {
                    putString("Name", "minecraft:redstone_lamp")
                    put("Properties", CompoundTag().apply { putString("lit", lit) })
                })
            }
        }
        section.putByte("Y", -1)
        section.put("block_states", CompoundTag().apply {
            put("palette", palette)
            putLongArray("data", LongArray(256).apply { this[0] = 0x21L shl 56 })
        })
        return CompoundTag().apply {
            putInt("DataVersion", 3218)
            putInt("xPos", -1)
            putInt("zPos", 0)
            putString("Status", "full")
            putLong("LastUpdate", 123)
            putBoolean("isLightOn", false) // Starlight checks presence, not the vanilla flag value.
            putInt("starlight.light_version", 8)
            put("sections", ListTag().apply { add(section) })
        }
    }

    @Test
    fun `palette state not propagated light identifies legacy lamps and commit is deferred`() {
        val decoder = SavedChunkDecoder()
        val section = CompoundTag()
        val tag = chunk(section)
        val original = tag.copy()
        val map = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.DEFAULT)
        val result = decoder.decode(tag, pos, "world", bounds, true, { false }, map::includes)
        assertNull(result.skipReason())
        assertEquals(original, tag)
        assertEquals(0L, map.metadata()["plotted_sources"])
        val csv = StringWriter()
        val summary = result.prepared().commit(csv, null, map)
        assertEquals(1L, summary.sources())
        assertEquals(1L, map.metadata()["plotted_sources"])
        assertEquals("\"world\",-1,-16,0,-1,0,\"REDSTONE_LAMP\",\"minecraft:redstone_lamp[lit=true]\",15,0,15,123\n", csv.toString())
    }

    @Test
    fun `modern sections mix default block ids and explicit states without changing the saved tag`() {
        val section = CompoundTag()
        val tag = chunk(section).apply {
            putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version())
            remove("Status")
            putString("status", "minecraft:full")
            putInt("starlight.light_version", 11)
        }
        val palette = section.getCompoundOrEmpty("block_states").getListOrEmpty("palette")
        palette[0] = StringTag.valueOf("minecraft:air")
        palette[1] = StringTag.valueOf("minecraft:torch")
        palette[2] = CompoundTag().apply {
            putString("id", "minecraft:redstone_lamp")
            put("properties", CompoundTag().apply { putString("lit", "true") })
        }
        val original = tag.copy()
        val decoder = SavedChunkDecoder()
        val result = decoder.decode(tag, pos, "world", bounds, true, { false }, { true })
        assertNull(result.skipReason())
        val csv = StringWriter()
        val map = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.DEFAULT)
        assertEquals(2L, result.prepared().commit(csv, null, map).sources())
        assertEquals(
            "\"world\",-2,-16,0,-1,0,\"TORCH\",\"minecraft:torch\",14,0,15,123\n" +
                "\"world\",-1,-16,0,-1,0,\"REDSTONE_LAMP\",\"minecraft:redstone_lamp[lit=true]\",15,0,15,123\n",
            csv.toString()
        )
        assertEquals(original, tag)
        palette[1] = StringTag.valueOf("minecraft:unknown_block")
        assertFailsWith<IllegalArgumentException> {
            decoder.decode(tag, pos, "world", bounds, true, { false }, { true })
        }
    }

    @Test
    fun `sky defaults respect dimension and starlight state and invalid layers are rejected`() {
        val section = CompoundTag()
        val tag = chunk(section)
        val decoder = SavedChunkDecoder()
        fun skySum(hasSky: Boolean): Int {
            val result = decoder.decode(tag, pos, "world", bounds, hasSky, { false }, { true })
            return result.prepared().summary().chunkCsv().split(',')[17].toInt()
        }
        assertEquals(0, skySum(false))
        assertEquals(30, skySum(true))
        section.putInt("starlight.skylight_state", 1)
        assertEquals(0, skySum(true))
        section.putInt("starlight.skylight_state", 2)
        section.putByteArray("SkyLight", ByteArray(2048).apply { this[7] = 0x37 })
        assertEquals(10, skySum(true))
        section.putByteArray("SkyLight", ByteArray(10))
        assertFailsWith<IllegalArgumentException> { skySum(true) }
    }

    @Test
    fun `dark palette still validates index array length`() {
        val section = CompoundTag()
        val tag = chunk(section)
        val states = section.getCompoundOrEmpty("block_states")
        states.getListOrEmpty("palette").removeAt(2)
        states.putLongArray("data", LongArray(255))
        assertFailsWith<IllegalArgumentException> {
            SavedChunkDecoder().decode(tag, pos, "world", bounds, true, { false }, { true })
        }
    }

    @Test
    fun `missing incomplete unknown and cancelled chunks cannot become scanned pixels`() {
        val decoder = SavedChunkDecoder()
        val tag = chunk(CompoundTag())
        fun reason(data: CompoundTag?, cancel: Boolean = false): String? =
            decoder.decode(data, pos, "world", bounds, true, { cancel }, { true }).skipReason()
        assertEquals("missing", reason(null))
        assertFailsWith<CancellationException> { reason(tag, true) }
        assertEquals("not_full", reason(tag.copy().apply { putString("Status", "minecraft:noise") }))
        assertEquals("unsupported_data_version", reason(tag.copy().apply { putInt("DataVersion", Int.MAX_VALUE) }))
        assertEquals("unsupported_light", reason(tag.copy().apply { remove("isLightOn") }))
        assertEquals("unsupported_light", reason(tag.copy().apply { putInt("starlight.light_version", 12) }))
        assertEquals("missing_section", reason(tag.copy().apply { remove("sections") }))
        assertFailsWith<IllegalArgumentException> { reason(tag.copy().apply { putInt("xPos", 1) }) }
    }

    companion object {
        init {
            val out = System.out
            val err = System.err
            try {
                SharedConstants.tryDetectVersion()
                Bootstrap.bootStrap()
            } finally {
                System.setOut(out)
                System.setErr(err)
            }
        }
    }
}
