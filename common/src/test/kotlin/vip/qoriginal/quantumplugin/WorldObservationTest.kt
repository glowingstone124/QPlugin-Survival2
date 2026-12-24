package vip.qoriginal.quantumplugin

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.PlayerInventory
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WorldObservationTest {
    private inline fun <reified T> stub(crossinline read: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> read(method.name) } as T

    @Test fun `condition reads no position or inventory`() {
        val player = stub<Player> { method ->
            when (method) {
                "getHealth" -> 16.0
                "getAbsorptionAmount" -> 2.0
                "getFoodLevel" -> 18
                "getSaturation" -> 4f
                "getRemainingAir" -> 300
                "getFireTicks" -> -20
                "getLevel" -> 42
                "getActivePotionEffects" -> emptyList<Any>()
                else -> error(method)
            }
        }
        val result = WorldObservation.capture(player, "condition")
        assertEquals(setOf("captured_at_ms", "condition"), result.keySet())
        assertEquals(42, result.getAsJsonObject("condition")["xp_level"].asInt)
        assertEquals(0, result.getAsJsonObject("condition")["fire_ticks"].asInt)
        assertNull(WorldObservation.capture(player, "unknown"))
    }

    @Test fun `mob lookup skips missing chunks and excludes player targets`() {
        var loaded = false
        val world = stub<World> { method ->
            assertEquals("isChunkLoaded", method)
            loaded
        }
        val other = stub<Player> { error("Unexpected player inspection $it") }
        val player = stub<Player> { method ->
            when (method) {
                "getEyeLocation" -> Location(world, 0.0, 70.0, 0.0)
                "getWorld" -> world
                "getTargetEntity" -> if (loaded) other else error("Unloaded ray")
                else -> error(method)
            }
        }
        assertNull(WorldObservation.capture(player, "target_mob"))
        loaded = true
        val result = WorldObservation.capture(player, "target_mob").getAsJsonObject("target_mob")
        assertEquals(setOf("found"), result.keySet())
        assertEquals(false, result["found"].asBoolean)
    }

    @Test fun `equipment only checks worn and held slots`() {
        val inventory = stub<PlayerInventory> { method ->
            when (method) {
                "getItemInMainHand", "getItemInOffHand", "getHelmet", "getChestplate", "getLeggings", "getBoots" -> null
                else -> error(method)
            }
        }
        val player = stub<Player> { method ->
            assertEquals("getInventory", method)
            inventory
        }
        val result = WorldObservation.capture(player, "equipment")
        assertEquals(setOf("captured_at_ms", "equipment"), result.keySet())
        assertEquals(0, result.getAsJsonObject("equipment").size())
    }
}
