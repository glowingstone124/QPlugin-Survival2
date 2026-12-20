package vip.qoriginal.quantumplugin.lightscan;

import ca.spottedleaf.concurrentutil.executor.Cancellable;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Paper 26.2 adapter. Request the saved tag through the server's own read/write queue, never open live sectors. */
final class SavedChunkReader {
    static final int WINDOW = 32;
    static final int THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 4);
    private final ServerLevel level;
    private final boolean hasSky;
    private final ThreadLocal<SavedChunkDecoder> decoders = ThreadLocal.withInitial(SavedChunkDecoder::new);

    SavedChunkReader(World world) {
        level = ((CraftWorld) world).getHandle();
        hasSky = level.dimensionType().hasSkyLight();
    }

    CompletableFuture<SavedChunkDecoder.Result> read(RegionChunkIndex.Position pos, String world,
            ScanBounds bounds, BooleanSupplier cancelled, Predicate<String> plot, Executor executor) {
        CompletableFuture<CompoundTag> tag = new CompletableFuture<>();
        Cancellable request = MoonriseRegionFileIO.loadDataAsync(level, pos.x(), pos.z(),
                MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (data, failure) -> {
                    if (failure == null) tag.complete(data);
                    else tag.completeExceptionally(failure);
                }, false, Priority.LOW);
        CompletableFuture<SavedChunkDecoder.Result> result = tag.thenApplyAsync(data ->
                decoders.get().decode(data, pos, world, bounds, hasSky, cancelled, plot), executor);
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled() && tag.cancel(false)) request.cancel();
        });
        return result;
    }
}
