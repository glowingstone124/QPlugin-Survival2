package vip.qoriginal.quantumplugin.lightscan

import java.io.StringWriter
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlin.test.assertFailsWith
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSourceMapTest {
    @Test
    fun `map is north up and distinguishes missing dark and source pixels`() {
        val map = LightSourceMap.create(ScanBounds(-16, 0, 0, 16, 0, 16), emptyList(), LightSourceMap.Filter.DEFAULT)
        map.accept(-16, 0, 14)
        map.markScanned(-1, 0, ScanBounds(-16, 0, 0, 16, 0, 16))

        assertEquals(33, map.width())
        assertEquals(17, map.height())
        assertEquals(1, map.blocksPerPixel())
        assertEquals(15, map.pixelValue(0, 0))
        assertEquals(1, map.pixelValue(15, 15))
        assertEquals(0, map.pixelValue(32, 16))

        val directory = Files.createTempDirectory("qo-light-map-test")
        try {
            val output = directory.resolve("sources.png")
            map.write(output)
            val image = ImageIO.read(output.toFile())
            assertEquals(33, image.width)
            assertEquals(17, image.height)
            assertEquals("sources.png", map.metadata()["file"])
            assertEquals(0, image.getRGB(32, 16) ushr 24)
            assertTrue((image.getRGB(0, 0) ushr 16 and 255) > 220, "single torch should be bright")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `wide maps downsample to at most 8k without a huge test allocation`() {
        val map = LightSourceMap.create(ScanBounds(-30_000_000, 0, 0, 30_000_000, 0, 0), emptyList(), LightSourceMap.Filter.DEFAULT)
        assertTrue(map.width() <= LightSourceMap.MAX_DIMENSION)
        assertEquals(1, map.height())
        assertTrue(map.blocksPerPixel() > 1)
        map.accept(30_000_000, 0, 15)
        assertTrue(map.pixelValue(map.width() - 1, 0) > 1)
    }

    @Test
    fun `filter changes only the PNG and preserves underground lamps`() {
        val bounds = ScanBounds(0, -50, 0, 4, -50, 0)
        val materials = listOf("LAVA", "GLOW_LICHEN", "TORCH", "SEA_LANTERN", "LIGHT")
        val volume = LightScanCsv.Volume { x, _, _ -> LightScanCsv.State(materials[x], "", 14, 14, 0) }
        val filtered = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.DEFAULT)
        val city = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.HIDE_INVISIBLE)
        val all = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.ALL)
        fun render(map: LightSourceMap): Pair<LightScanCsv.Summary, String> {
            val rows = StringWriter()
            val result = LightScanCsv.scanTo("world", 0, 0, 123L, bounds, volume, { false }, false, rows, null, map)
            map.markScanned(0, 0, bounds)
            return result to rows.toString()
        }
        val full = render(all)
        assertEquals(full, render(filtered))
        assertEquals(full, render(city))
        assertEquals(5L, full.first.sources())
        assertEquals(5L, all.metadata()["plotted_sources"])
        assertEquals(3L, filtered.metadata()["plotted_sources"])
        assertEquals(2L, city.metadata()["plotted_sources"])
        assertTrue("LIGHT" in city.metadata()["excluded_materials"] as Set<*>)
        assertEquals(listOf(1, 1, 15, 15, 1), materials.indices.map { city.pixelValue(it, 0) })
        assertEquals(listOf(1, 1, 15, 15, 15), materials.indices.map { filtered.pixelValue(it, 0) })
        assertEquals(listOf(15, 15, 15, 15, 15), materials.indices.map { all.pixelValue(it, 0) })
    }

    @Test
    fun `cancel during the last row does not publish partial sources`() {
        val bounds = ScanBounds(0, 0, 0, 0, 0, 0)
        val map = LightSourceMap.create(bounds, emptyList(), LightSourceMap.Filter.DEFAULT)
        val rows = StringWriter()
        var cancelled = false
        assertFailsWith<CancellationException> {
            LightScanCsv.scanTo("world", 0, 0, 123L, bounds, { _, _, _ ->
                cancelled = true
                LightScanCsv.State("TORCH", "", 14, 14, 0)
            }, { cancelled }, false, rows, null, map)
        }
        assertEquals("", rows.toString())
        assertEquals(0, map.pixelValue(0, 0))
        assertEquals(0L, map.metadata()["plotted_sources"])
    }
}
