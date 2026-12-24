package vip.qoriginal.quantumplugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.entity.LivingEntity;

import org.bukkit.inventory.ItemStack;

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
            data.addProperty("target_state", target.getBlockData().getAsString());
            data.addProperty("target_light", target.getLightLevel());
            data.addProperty("target_sky_light", target.getLightFromSky());
            data.addProperty("target_block_light", target.getLightFromBlocks());
            // Checking incoming power can touch an adjacent chunk at the end of the ray.
            if (loaded(target.getWorld(), target.getX(), target.getZ(), 1)) data.addProperty("target_power", target.getBlockPower());
            data.addProperty("target_x", target.getX());
            data.addProperty("target_y", target.getY());
            data.addProperty("target_z", target.getZ());
        }
        return data;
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
        JsonObject result = new JsonObject();
        result.addProperty("captured_at_ms", System.currentTimeMillis());
        result.add("inventory", counts);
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
                                if (scope.equals("inventory")) result.add("scene", inventory(player));
                                else if (scope.equals("scene")) result.add("scene", capture(player));
                            }
                            Request.sendPostRequest(base + "results", result.toString(), headers, 3000);
                        });
                    });
        }, 1L, 5L);
    }
}
