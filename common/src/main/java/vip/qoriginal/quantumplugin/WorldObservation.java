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
        int x = eye.getBlockX(), z = eye.getBlockZ();
        for (int cx = (x - 6) >> 4; cx <= (x + 6) >> 4; cx++) {
            for (int cz = (z - 6) >> 4; cz <= (z + 6) >> 4; cz++) {
                if (!player.getWorld().isChunkLoaded(cx, cz)) return data;
            }
        }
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
            data.addProperty("target_x", target.getX());
            data.addProperty("target_y", target.getY());
            data.addProperty("target_z", target.getZ());
        }
        return data;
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
                            JsonObject query = JsonParser.parseString(response.body).getAsJsonObject();
                            Player player = Bukkit.getPlayerExact(query.get("name").getAsString());
                            JsonObject result = new JsonObject();
                            result.add("id", query.get("id"));
                            if (eligible(player) && filter.test(player)) result.add("scene", capture(player));
                            Request.sendPostRequest(base + "results", result.toString(), headers, 3000);
                        });
                    });
        }, 1L, 5L);
    }
}
