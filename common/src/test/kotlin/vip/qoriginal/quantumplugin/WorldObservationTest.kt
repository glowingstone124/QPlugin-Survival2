package vip.qoriginal.quantumplugin

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WorldObservationTest {
    private inline fun <reified T> stub(crossinline read: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> read(method.name) } as T

    private fun stack(material: Material, count: Int): ItemStack = object : ItemStack() {
        override fun getType(): Material = material
        override fun getAmount(): Int = count
        override fun isEmpty(): Boolean = count == 0
    }

    @Test fun `hotbar only reads nine numbered slots and the selection`() {
        val indices = mutableListOf<Int>()
        val inventory = Proxy.newProxyInstance(PlayerInventory::class.java.classLoader,
            arrayOf(PlayerInventory::class.java)) { _, method, args ->
            when (method.name) {
                "getHeldItemSlot" -> 8
                "getItem" -> {
                    val index = args[0] as Int
                    indices.add(index)
                    when (index) {
                        1 -> stack(Material.AIR, 0)
                        8 -> stack(Material.TORCH, 17)
                        else -> null
                    }
                }
                else -> error(method.name)
            }
        } as PlayerInventory
        val player = stub<Player> { method ->
            assertEquals("getInventory", method)
            inventory
        }
        val result = WorldObservation.capture(player, "hotbar").getAsJsonObject("hotbar")
        assertEquals((0..8).toList(), indices)
        assertEquals(9, result["selected"].asInt)
        val item = result.getAsJsonArray("slots").single().asJsonObject
        assertEquals(setOf("slot", "type", "count"), item.keySet())
        assertEquals(9, item["slot"].asInt)
        assertEquals("TORCH", item["type"].asString)
        assertEquals(17, item["count"].asInt)
    }

    @Test fun `connection omits unavailable timings and never reads client identity or address`() {
        val server = stub<Server> { method ->
            when (method) {
                "getTPS" -> doubleArrayOf(19.9, 19.2, 19.6)
                "getAverageTickTime" -> Double.NaN
                else -> error(method)
            }
        }
        val player = stub<Player> { method ->
            when (method) {
                "getServer" -> server
                "getPing" -> 53
                "getClientViewDistance" -> 16
                "getViewDistance" -> 10
                "getSimulationDistance" -> 6
                else -> error(method)
            }
        }
        val result = WorldObservation.capture(player, "connection").getAsJsonObject("connection")
        assertEquals(setOf("ping_ms", "client_view_chunks", "view_chunks", "simulation_chunks", "tps_1m"), result.keySet())
        assertEquals(19.9, result["tps_1m"].asDouble)
        assertEquals(53, result["ping_ms"].asInt)
    }

    @Test fun `block lookup skips unloaded rays and distinguishes a miss`() {
        var loaded = false
        val world = stub<World> { method ->
            assertEquals("isChunkLoaded", method)
            loaded
        }
        val player = stub<Player> { method ->
            when (method) {
                "getEyeLocation" -> Location(world, 15.0, 70.0, -1.0)
                "getWorld" -> world
                "getTargetBlockExact" -> if (loaded) null else error("Unloaded ray")
                else -> error(method)
            }
        }
        assertNull(WorldObservation.capture(player, "target_block"))
        loaded = true
        val result = WorldObservation.capture(player, "target_block").getAsJsonObject("target_block")
        assertEquals(setOf("found"), result.keySet())
        assertEquals(false, result["found"].asBoolean)
    }

    @Test fun `block hit describes state and tool without disclosing coordinates`() {
        val world = stub<World> { method ->
            assertEquals("isChunkLoaded", method)
            true
        }
        val state = stub<BlockData> { method ->
            when (method) {
                "getAsString" -> "minecraft:diamond_ore"
                "requiresCorrectToolForDrops", "isPreferredTool" -> true
                else -> error(method)
            }
        }
        val block = stub<Block> { method ->
            when (method) {
                "getWorld" -> world
                "getX", "getZ" -> 7
                "getBlockData" -> state
                "getLightLevel", "getLightFromBlocks" -> 12.toByte()
                "getLightFromSky" -> 0.toByte()
                "getBlockPower" -> 0
                else -> error(method)
            }
        }
        val inventory = stub<PlayerInventory> { method ->
            assertEquals("getItemInMainHand", method)
            stack(Material.DIAMOND_PICKAXE, 1)
        }
        val player = stub<Player> { method ->
            when (method) {
                "getEyeLocation" -> Location(world, 8.0, 12.0, 8.0)
                "getWorld" -> world
                "getTargetBlockExact" -> block
                "getInventory" -> inventory
                else -> error(method)
            }
        }
        val result = WorldObservation.capture(player, "target_block").getAsJsonObject("target_block")
        assertEquals(setOf("found", "target_state", "target_light", "target_sky_light", "target_block_light",
            "target_power", "main_hand", "requires_correct_tool", "preferred_tool"), result.keySet())
        assertEquals(true, result["found"].asBoolean)
        assertEquals("minecraft:diamond_ore", result["target_state"].asString)
        assertEquals("DIAMOND_PICKAXE", result["main_hand"].asString)
        assertEquals(true, result["preferred_tool"].asBoolean)
    }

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
