package vip.qoriginal.quantumplugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.entity.LivingEntity;

import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.entity.Entity;

import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicBoolean;

final class WorldObservation {
    private WorldObservation() {}

    static boolean eligible(Player player) {
        return player != null && player.isOnline() && !player.getScoreboardTags().contains("guest")
                && !player.getScoreboardTags().contains("visitor") && !player.getScoreboardTags().contains("visitor_login");
    }

    // Main thread only. Never send custom names, signs, item metadata or container contents.
    static JsonObject capture(Player player) {
        Location pos = player.getLocation();
        JsonObject data = new JsonObject();
        data.addProperty("captured_at_ms", System.currentTimeMillis());
        data.addProperty("dimension", player.getWorld().getKey().toString());
        data.addProperty("x", pos.getBlockX());
        data.addProperty("y", pos.getBlockY());
        data.addProperty("z", pos.getBlockZ());
        data.addProperty("facing", player.getFacing().name());
        data.addProperty("biome", pos.getBlock().getBiome().getKey().toString());
        data.addProperty("light", pos.getBlock().getLightLevel());
        data.addProperty("time_ticks", player.getWorld().getTime());
        data.addProperty("storm", player.getWorld().hasStorm());
        data.addProperty("health", player.getHealth());
        data.addProperty("food", player.getFoodLevel());
        data.addProperty("main_hand", player.getInventory().getItemInMainHand().getType().name());
        data.addProperty("below", pos.getBlock().getRelative(0, -1, 0).getType().name());
        Location eye = player.getEyeLocation();
        // Only ray trace when every chunk intersecting the short ray's bounds is resident.
        if (!loaded(player.getWorld(), eye.getBlockX(), eye.getBlockZ(), 6)) return data;
        JsonArray nearby = new JsonArray();
        int checked = 0;
        for (LivingEntity entity : player.getWorld().getNearbyLivingEntities(pos, 5)) {
            if (++checked > 32 || nearby.size() >= 8) break;
            if (entity instanceof Player || entity.isInvisible() || !player.canSee(entity) || !player.hasLineOfSight(entity)) continue;
            JsonObject mob = new JsonObject();
            mob.addProperty("type", entity.getType().name());
            mob.addProperty("distance", Math.round(pos.distance(entity.getLocation())));
            nearby.add(mob);
        }
        data.add("nearby_mobs", nearby);
        Block target = player.getTargetBlockExact(6);
        if (target != null) {
            describeBlock(data, target);
            data.addProperty("target_x", target.getX());
            data.addProperty("target_y", target.getY());
            data.addProperty("target_z", target.getZ());
        }
        return data;
    }

    private static BlockData describeBlock(JsonObject data, Block target) {
        BlockData state = target.getBlockData();
        data.addProperty("target_state", state.getAsString());
        data.addProperty("target_light", target.getLightLevel());
        data.addProperty("target_sky_light", target.getLightFromSky());
        data.addProperty("target_block_light", target.getLightFromBlocks());
        if (loaded(target.getWorld(), target.getX(), target.getZ(), 1)) data.addProperty("target_power", target.getBlockPower());
        return state;
    }

    private static JsonObject targetBlock(Player player) {
        Location eye = player.getEyeLocation();
        if (!loaded(player.getWorld(), eye.getBlockX(), eye.getBlockZ(), 6)) return null;
        Block target = player.getTargetBlockExact(6);
        JsonObject result = new JsonObject();
        result.addProperty("found", target != null);
        if (target != null) {
            BlockData state = describeBlock(result, target);
            ItemStack held = player.getInventory().getItemInMainHand();
            result.addProperty("main_hand", held.getType().name());
            result.addProperty("requires_correct_tool", state.requiresCorrectToolForDrops());
            result.addProperty("preferred_tool", state.isPreferredTool(held));
        }
        return result;
    }

    private static boolean loaded(org.bukkit.World world, int x, int z, int radius) {
        for (int cx = (x - radius) >> 4; cx <= (x + radius) >> 4; cx++) {
            for (int cz = (z - radius) >> 4; cz <= (z + radius) >> 4; cz++) {
                if (!world.isChunkLoaded(cx, cz)) return false;
            }
        }
        return true;
    }

    private static JsonObject inventory(Player player) {
        JsonObject counts = new JsonObject();
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getAmount() <= 0 || stack.getType().isAir()) continue;
            String material = stack.getType().name();
            int previous = counts.has(material) ? counts.get(material).getAsInt() : 0;
            counts.addProperty(material, previous + stack.getAmount());
        }
        return counts;
    }

    private static JsonObject hotbar(Player player) {
        PlayerInventory inventory = player.getInventory();
        JsonObject result = new JsonObject();
        result.addProperty("selected", inventory.getHeldItemSlot() + 1);
        JsonArray slots = new JsonArray();
        for (int index = 0; index < 9; index++) {
            ItemStack stack = inventory.getItem(index);
            if (stack == null || stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("slot", index + 1);
            item.addProperty("type", stack.getType().name());
            item.addProperty("count", stack.getAmount());
            slots.add(item);
        }
        result.add("slots", slots);
        return result;
    }

    private static JsonObject connection(Player player) {
        Server server = player.getServer();
        JsonObject result = new JsonObject();
        result.addProperty("ping_ms", player.getPing());
        result.addProperty("client_view_chunks", player.getClientViewDistance());
        result.addProperty("view_chunks", player.getViewDistance());
        result.addProperty("simulation_chunks", player.getSimulationDistance());
        double mspt = server.getAverageTickTime();
        double[] tps = server.getTPS();
        if (Double.isFinite(mspt) && mspt > 0) result.addProperty("mspt", mspt);
        if (tps.length > 0 && Double.isFinite(tps[0]) && tps[0] > 0) result.addProperty("tps_1m", tps[0]);
        return result;
    }

    private static JsonObject equipment(Player player) {
        PlayerInventory slots = player.getInventory();
        JsonObject gear = new JsonObject();
        item(gear, "main_hand", slots.getItemInMainHand());
        item(gear, "off_hand", slots.getItemInOffHand());
        item(gear, "helmet", slots.getHelmet());
        item(gear, "chestplate", slots.getChestplate());
        item(gear, "leggings", slots.getLeggings());
        item(gear, "boots", slots.getBoots());
        return gear;
    }

    private static void item(JsonObject gear, String slot, ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return;
        JsonObject data = new JsonObject();
        data.addProperty("type", stack.getType().name());
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof Damageable damage) {
            int max = damage.hasMaxDamage() ? damage.getMaxDamage() : stack.getType().getMaxDurability();
            if (max > 0) {
                data.addProperty("durability", Math.max(0, max - damage.getDamage()));
                data.addProperty("max_durability", max);
                data.addProperty("unbreakable", meta.isUnbreakable());
            }
        }
        JsonObject enchants = new JsonObject();
        stack.getEnchantments().forEach((key, level) -> enchants.addProperty(key.getKey().toString(), level));
        data.add("enchantments", enchants);
        gear.add(slot, data);
    }

    private static JsonObject condition(Player player) {
        JsonObject status = new JsonObject();
        status.addProperty("health", player.getHealth());
        status.addProperty("absorption", player.getAbsorptionAmount());
        status.addProperty("food", player.getFoodLevel());
        status.addProperty("saturation", player.getSaturation());
        status.addProperty("air_ticks", player.getRemainingAir());
        status.addProperty("fire_ticks", Math.max(0, player.getFireTicks()));
        status.addProperty("xp_level", player.getLevel());
        JsonArray effects = new JsonArray();
        for (PotionEffect effect : player.getActivePotionEffects()) {
            JsonObject data = new JsonObject();
            data.addProperty("type", effect.getType().getKey().toString());
            data.addProperty("level", effect.getAmplifier() + 1);
            data.addProperty("ticks", effect.isInfinite() ? -1 : effect.getDuration());
            effects.add(data);
        }
        status.add("effects", effects);
        return status;
    }

    private static JsonObject targetMob(Player player) {
        Location eye = player.getEyeLocation();
        if (!loaded(player.getWorld(), eye.getBlockX(), eye.getBlockZ(), 7)) return null;
        JsonObject result = new JsonObject();
        result.addProperty("found", false);
        Entity target = player.getTargetEntity(6, false);
        if (!(target instanceof LivingEntity mob) || mob instanceof Player || mob.isInvisible()
                || !player.canSee(mob) || !player.hasLineOfSight(mob)) return result;
        result.addProperty("found", true);
        result.addProperty("type", mob.getType().name());
        result.addProperty("health", mob.getHealth());
        result.addProperty("distance", Math.round(player.getLocation().distance(mob.getLocation()) * 10) / 10.0);
        return result;
    }

    static JsonObject capture(Player player, String scope) {
        if (scope.equals("scene")) return capture(player);
        JsonObject details = switch (scope) {
            case "inventory" -> inventory(player);
            case "hotbar" -> hotbar(player);
            case "connection" -> connection(player);
            case "equipment" -> equipment(player);
            case "condition" -> condition(player);
            case "target_mob" -> targetMob(player);
            case "target_block" -> targetBlock(player);
            default -> null;
        };
        if (details == null) return null;
        JsonObject result = new JsonObject();
        result.addProperty("captured_at_ms", System.currentTimeMillis());
        result.add(scope, details);
        return result;
    }

    static void listen(Predicate<Player> filter) {
        JavaPlugin plugin = PluginContext.getPlugin();
        AtomicBoolean polling = new AtomicBoolean();
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (!polling.compareAndSet(false, true)) return;
            String base = Config.INSTANCE.getAPI_ENDPOINT() + "/qo/asking/v1/world/";
            Optional<Map<String, String>> headers = Optional.of(Map.of("Authorization", Config.INSTANCE.getAPI_SECRET()));
            Request.sendPostRequestWithStatus(base + "poll", "{}", headers, 25000)
                    .whenComplete((response, error) -> {
                        if (!plugin.isEnabled()) return;
                        if (error != null || response.status != 200) {
                            Bukkit.getScheduler().runTaskLater(plugin, () -> polling.set(false), 200L);
                            return;
                        }
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            polling.set(false);
                            if (response.body.isBlank()) return;
                            JsonObject query;
                            try {
                                query = JsonParser.parseString(response.body).getAsJsonObject();
                            } catch (RuntimeException malformed) {
                                return;
                            }
                            for (String field : new String[]{"id", "name", "scope"}) {
                                if (field.equals("scope") && !query.has(field)) continue;
                                if (!query.has(field) || !query.get(field).isJsonPrimitive()
                                        || !query.getAsJsonPrimitive(field).isString()) return;
                            }
                            String scope = query.has("scope") ? query.get("scope").getAsString() : "scene";
                            Player player = Bukkit.getPlayerExact(query.get("name").getAsString());
                            JsonObject result = new JsonObject();
                            result.add("id", query.get("id"));
                            if (eligible(player) && filter.test(player)) {
                                result.add("scene", capture(player, scope));
                            }
                            Request.sendPostRequest(base + "results", result.toString(), headers, 3000);
                        });
                    });
        }, 1L, 5L);
    }
}
