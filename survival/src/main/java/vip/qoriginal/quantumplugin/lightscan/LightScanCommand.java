package vip.qoriginal.quantumplugin.lightscan;

import com.google.gson.GsonBuilder;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import vip.qoriginal.quantumplugin.CommandMessages;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;

/** One job at a time, bounded chunk-load batches; live world access stays on the server thread. */
public final class LightScanCommand implements TabExecutor, Listener, AutoCloseable {
    private static final String PERMISSION = "quantum.lightscan";
    private static final String LIGHTING_FLAG = "--lighting";
    private static final String SAVED_FLAG = "--saved";
    private static final String ALL_SOURCES_FLAG = "--all-sources";
    private static final String HIDE_INVISIBLE_FLAG = "--hide-invisible";
    private static final int SNAPSHOT_BATCH_SIZE = 8;
    private static final int MAX_REQUESTS_PER_TICK = 2 * SNAPSHOT_BATCH_SIZE;
    private static final LightScanCsv.State[] UNLIT = new LightScanCsv.State[16];
    static {
        for (int sky = 0; sky < UNLIT.length; sky++) {
            UNLIT[sky] = new LightScanCsv.State("", "", 0, 0, sky);
        }
    }

    private final JavaPlugin plugin;
    private final LightScanWorker worker = new LightScanWorker();
    private volatile boolean closed;
    private volatile Job job;

    public LightScanCommand(JavaPlugin plugin) {
        this.plugin = plugin;
        var command = Objects.requireNonNull(plugin.getCommand("lightscan"));
        command.setExecutor(this);
        command.setTabCompleter(this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            CommandMessages.error(sender, "你没有光源扫描权限。");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
            Job current = job;
            CommandMessages.info(sender, current == null ? "没有扫描任务。" : current.describe());
        } else if (args.length == 1 && args[0].equalsIgnoreCase("cancel")) {
            Job current = job;
            if (current == null || !current.running()) CommandMessages.warning(sender, "没有正在运行的扫描任务。");
            else {
                current.cancel();
                CommandMessages.info(sender, "已请求取消；已完成的区块数据会保留，并标记为不完整导出。");
            }
        } else if (args.length > 0 && args[0].equalsIgnoreCase("scan")) {
            try {
                start(sender, args);
            } catch (IllegalArgumentException exception) {
                CommandMessages.error(sender, exception.getMessage());
            }
        } else help(sender);
        return true;
    }

    private void start(CommandSender sender, String[] args) {
        if (closed) throw new IllegalArgumentException("扫描服务已关闭。");
        if (job != null && job.running()) throw new IllegalArgumentException("已有扫描任务，请先查询 status 或 cancel。");
        boolean includeLighting = false;
        LightSourceMap.Filter filter = LightSourceMap.Filter.DEFAULT;
        boolean saved = false;
        int scanArgumentCount = args.length;
        while (scanArgumentCount > 2 && args[scanArgumentCount - 1].startsWith("--")) {
            String flag = args[--scanArgumentCount];
            if (flag.equalsIgnoreCase(LIGHTING_FLAG) && !includeLighting) includeLighting = true;
            else if (flag.equalsIgnoreCase(SAVED_FLAG) && !saved) saved = true;
            else if (flag.equalsIgnoreCase(ALL_SOURCES_FLAG) || flag.equalsIgnoreCase(HIDE_INVISIBLE_FLAG)) {
                if (filter != LightSourceMap.Filter.DEFAULT) {
                    throw new IllegalArgumentException("--all-sources 和 --hide-invisible 不能重复或同时使用。");
                }
                filter = flag.equalsIgnoreCase(ALL_SOURCES_FLAG) ? LightSourceMap.Filter.ALL : LightSourceMap.Filter.HIDE_INVISIBLE;
            } else throw new IllegalArgumentException("未知或重复的参数: " + flag);
        }
        if (saved && includeLighting) throw new IllegalArgumentException("--saved 仅支持光源和区块汇总，不能与 --lighting 同用。");
        if (scanArgumentCount != 2 && scanArgumentCount != 6 && scanArgumentCount != 8) {
            help(sender);
            return;
        }
        World world = plugin.getServer().getWorld(args[1]);
        if (world == null) throw new IllegalArgumentException("找不到已加载的世界: " + args[1]);
        ScanBounds bounds = null;
        if (scanArgumentCount >= 6) {
            try {
                int x1 = Integer.parseInt(args[2]);
                int z1 = Integer.parseInt(args[3]);
                int x2 = Integer.parseInt(args[4]);
                int z2 = Integer.parseInt(args[5]);
                int minY = scanArgumentCount == 8 ? Integer.parseInt(args[6]) : world.getMinHeight();
                int maxY = scanArgumentCount == 8 ? Integer.parseInt(args[7]) : world.getMaxHeight() - 1;
                if (minY < world.getMinHeight() || maxY >= world.getMaxHeight()) {
                    throw new IllegalArgumentException("Y 范围必须在 " + world.getMinHeight() + " 到 " + (world.getMaxHeight() - 1) + " 内。");
                }
                bounds = new ScanBounds(Math.min(x1, x2), minY, Math.min(z1, z2),
                        Math.max(x1, x2), maxY, Math.max(z1, z2));
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("坐标必须为整数。");
            }
        }
        List<RegionChunkIndex.Position> loaded = new ArrayList<>();
        if (!saved) {
            for (var chunk : world.getLoadedChunks()) loaded.add(new RegionChunkIndex.Position(chunk.getX(), chunk.getZ()));
        }
        String dimension = switch (world.getEnvironment()) {
            case NETHER -> "DIM-1";
            case THE_END -> "DIM1";
            default -> "";
        };
        Path worldFolder = world.getWorldFolder().toPath();
        Job next = new Job(world, sender, bounds, loaded, worldFolder, dimension, includeLighting, filter,
                saved ? new SavedChunkReader(world) : null);
        job = next;
        worker.execute(() -> run(next));
        String exportMode = includeLighting ? "已启用逐方块亮度 CSV" : "仅导出光源与区块汇总";
        String mapMode = switch (filter) {
            case DEFAULT -> "隐藏常见天然光源（--all-sources 显示全部）";
            case HIDE_INVISIBLE -> "隐藏常见天然光源和隐形 LIGHT 方块";
            case ALL -> "显示所有光源";
        };
        CommandMessages.info(sender, "开始扫描世界 " + next.worldName + " 的光源统计；" + exportMode + "。PNG " + mapMode
                + (saved ? "。仅读取存档，不包含未保存的改动" : "。读取已保存/已加载区块")
                + "，不生成新地形。/lightscan status 查询进度。");
    }

    private void run(Job current) {
        String outcome = "completed";
        try {
            worker.requireWorkerThread();
            checkCancelled(current);
            Path parent = plugin.getDataFolder().toPath().resolve("light-scans");
            Files.createDirectories(parent);
            String name = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(current.started)
                    + "-" + UUID.randomUUID().toString().substring(0, 8);
            current.output = Files.createDirectory(parent.resolve(name));
            writeMetadata(current, "running", null);
            Path regions = current.worldFolder.resolve(current.dimension).resolve("region");
            if (!Files.exists(regions)) regions = current.worldFolder.resolve("region");
            long discoveryStarted = System.nanoTime();
            var chunks = RegionChunkIndex.discover(regions, current.loaded, current.bounds, () -> current.cancelled || closed);
            current.discoveryNanos = System.nanoTime() - discoveryStarted;
            current.total = chunks.size();
            current.sourceMap = LightSourceMap.create(current.requestedBounds, chunks, current.filter);
            current.state = "scanning";
            try (var sources = LightScanCsv.openGzip(current.output.resolve("sources.csv.gz"));
                 var summary = Files.newBufferedWriter(current.output.resolve("chunks.csv"), StandardCharsets.UTF_8);
                 var lighting = current.includeLighting
                         ? LightScanCsv.openLighting(current.output.resolve("lighting.csv.gz")) : null) {
                sources.write(LightScanCsv.SOURCES_HEADER);
                summary.write(LightScanCsv.CHUNKS_HEADER);
                if (lighting != null) lighting.write(LightScanCsv.LIGHTING_HEADER);
                if (current.saved != null) scanSaved(current, chunks.iterator(), sources, summary);
                else scanSnapshots(current, chunks.iterator(), sources, summary, lighting);
            } finally {
                current.cancelPendingRequests();
            }
            checkCancelled(current);
        } catch (CancellationException | InterruptedException exception) {
            outcome = "cancelled";
        } catch (Exception | LinkageError exception) {
            if (current.cancelled || closed) {
                outcome = "cancelled";
            } else {
                outcome = "failed";
                current.error = exception.toString();
                plugin.getLogger().log(Level.WARNING, "光源扫描失败", exception);
            }
        } finally {
            // Allow a partial export to be finalized even after an executor interruption.
            Thread.interrupted();
            if (current.cancelled || closed) outcome = "cancelled";
            if (current.output != null) {
                try {
                    try (var writer = Files.newBufferedWriter(current.output.resolve("materials.csv"), StandardCharsets.UTF_8)) {
                        LightScanCsv.writeMaterials(writer, current.materials);
                    }
                    LightSourceMap sourceMap = current.sourceMap;
                    if (sourceMap != null) {
                        try {
                            long mapStarted = System.nanoTime();
                            sourceMap.write(current.output.resolve("sources.png"));
                            current.sourceMapNanos = System.nanoTime() - mapStarted;
                            current.sourceMapMetadata = sourceMap.metadata();
                        } finally {
                            // Completed jobs stay queryable through /lightscan status; do not retain up to 64 MiB.
                            current.sourceMap = null;
                        }
                    }
                    if (current.cancelled || closed) outcome = "cancelled";
                    writeMetadata(current, outcome, Instant.now());
                } catch (IOException exception) {
                    outcome = "failed";
                    current.error = "无法写入导出汇总: " + exception;
                    current.sourceMap = null;
                    plugin.getLogger().log(Level.WARNING, current.error, exception);
                    try {
                        writeMetadata(current, outcome, Instant.now());
                    } catch (IOException metadataException) {
                        plugin.getLogger().log(Level.WARNING, "无法更新失败任务的 metadata.json", metadataException);
                    }
                }
            }
            current.state = outcome;
            notice(current.sender, current.describe());
        }
    }

    private void scanSnapshots(Job current, Iterator<RegionChunkIndex.Position> positions,
                               Writer sources, Writer summary, Writer lighting)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        SnapshotBatch next = nextBatch(current, positions);
        while (next != null) {
            SnapshotBatch batch = next;
            next = null;
            for (int index = 0; index < batch.positions().size(); index++) {
                checkCancelled(current);
                RegionChunkIndex.Position pos = batch.positions().get(index);
                CompletableFuture<ChunkSnapshot> request = batch.requests().get(index);
                ChunkSnapshot snapshot;
                long waitStarted = System.nanoTime();
                try {
                    snapshot = request.get(60, TimeUnit.SECONDS);
                } finally {
                    current.snapshotWaitNanos += System.nanoTime() - waitStarted;
                    request.cancel(false);
                    current.pendingRequests.remove(request);
                }
                // Only queue the next batch after the first result. This keeps at most two
                // batches resident and never dispatches two batches in the same scheduler task.
                if (!current.includeLighting && index == 0) next = nextBatch(current, positions);
                if (snapshot == null) {
                    current.skipped++;
                    continue;
                }
                long processingStarted = System.nanoTime();
                var result = processSnapshot(current, pos, snapshot, sources, lighting);
                commitSummary(current, pos, result, summary);
                current.processingNanos += System.nanoTime() - processingStarted;
            }
            if (current.includeLighting) next = nextBatch(current, positions);
        }
    }

    private record SavedRequest(RegionChunkIndex.Position pos, CompletableFuture<SavedChunkDecoder.Result> future) { }

    private void scanSaved(Job current, Iterator<RegionChunkIndex.Position> positions,
                           Writer sources, Writer summary)
            throws IOException, InterruptedException, TimeoutException {
        BooleanSupplier cancelled = () -> current.cancelled || closed || Thread.currentThread().isInterrupted();
        Predicate<String> plot = current.sourceMap::includes; // Only consults the immutable filter.
        ArrayDeque<SavedRequest> pending = new ArrayDeque<>(SavedChunkReader.WINDOW);
        try (ExecutorService pool = Executors.newFixedThreadPool(SavedChunkReader.THREADS,
                Thread.ofPlatform().daemon().name("QO-light-decode-", 0).factory())) {
            while (positions.hasNext() || !pending.isEmpty()) {
                while (positions.hasNext() && pending.size() < SavedChunkReader.WINDOW) {
                    checkCancelled(current);
                    RegionChunkIndex.Position pos = positions.next();
                    CompletableFuture<SavedChunkDecoder.Result> future = current.saved.read(pos, current.worldName,
                            current.bounds, cancelled, plot, pool);
                    current.pendingRequests.add(future);
                    pending.addLast(new SavedRequest(pos, future));
                }
                checkCancelled(current);
                SavedRequest request = pending.removeFirst();
                long started = System.nanoTime();
                SavedChunkDecoder.Result decoded;
                try {
                    decoded = request.future().get(60, TimeUnit.SECONDS);
                } catch (ExecutionException exception) {
                    throw new IOException("读取或解码存档区块失败: " + request.pos(), exception.getCause());
                } finally {
                    current.savedWaitNanos += System.nanoTime() - started;
                    request.future().cancel(false);
                    current.pendingRequests.remove(request.future());
                }
                checkCancelled(current);
                if (decoded.skipReason() != null) {
                    current.skipped++;
                    current.skipReasons.merge(decoded.skipReason(), 1, Integer::sum);
                    continue;
                }
                started = System.nanoTime();
                LightScanCsv.Summary result = decoded.prepared().commit(sources, null, current.sourceMap);
                commitSummary(current, request.pos(), result, summary);
                current.processingNanos += System.nanoTime() - started;
            }
        }
    }

    // Once a complete chunk has been appended to gzip, publish its summary and counters even on cancellation.
    private void commitSummary(Job current, RegionChunkIndex.Position pos, LightScanCsv.Summary result,
                               Writer summary) throws IOException {
        summary.write(result.chunkCsv());
        for (var entry : result.materials().entrySet()) {
            current.materials.merge(entry.getKey(), entry.getValue(), LightScanCsv::add);
        }
        current.sourceMap.markScanned(pos.x(), pos.z(), current.bounds);
        current.sources += result.sources();
        current.scanned++;
    }

    private LightScanCsv.Summary processSnapshot(Job current, RegionChunkIndex.Position pos, ChunkSnapshot snapshot,
                                                 Writer sources, Writer lighting) throws IOException {
        worker.requireWorkerThread();
        PackedLight packed = current.includeLighting ? null : PackedLight.tryRead(snapshot, current.bounds);
        BooleanSupplier cancelled = () -> current.cancelled || closed || Thread.currentThread().isInterrupted();
        if (packed != null) {
            Map<BlockData, LightScanCsv.State> emitters = new HashMap<>();
            LightScanCsv.Summary result = LightScanCsv.scanTo(current.worldName, pos.x(), pos.z(),
                    snapshot.getCaptureFullTime(), current.bounds, (x, y, z) -> {
                        // The row reader already has both light values and skips dark positions.
                        BlockData data = snapshot.getBlockData(x, y, z);
                        int emission = data.getLightEmission();
                        if (emission == 0) return UNLIT[0];
                        return emitters.computeIfAbsent(data, key -> new LightScanCsv.State(
                                key.getMaterial().name(), key.getAsString(), emission, 0, 0));
                    }, cancelled, false, sources, null, current.sourceMap, packed);
            current.packedChunks++;
            return result;
        }
        Map<Material, LightScanCsv.State[]> airStates = new EnumMap<>(Material.class);
        Map<Material, LightScanCsv.State[]> darkStates = new EnumMap<>(Material.class);
        Map<BlockData, LightScanCsv.State[]> states = new HashMap<>();
        return LightScanCsv.scanTo(current.worldName, pos.x(), pos.z(), snapshot.getCaptureFullTime(),
                current.bounds, (x, y, z) -> {
                    int blockLight = snapshot.getBlockEmittedLight(x, y, z);
                    int skyLight = snapshot.getBlockSkyLight(x, y, z);
                    // Only --lighting exports the material for non-sources. Keep both histograms exact.
                    if (!current.includeLighting && blockLight == 0) return UNLIT[skyLight];
                    Material material = snapshot.getBlockType(x, y, z);
                    if (material.isAir()) {
                        int lightIndex = blockLight * 16 + skyLight;
                        LightScanCsv.State[] variants = airStates.computeIfAbsent(material,
                                ignored -> new LightScanCsv.State[256]);
                        LightScanCsv.State cached = variants[lightIndex];
                        if (cached == null) {
                            cached = new LightScanCsv.State(material.name(), "", 0, blockLight, skyLight);
                            variants[lightIndex] = cached;
                        }
                        return cached;
                    }
                    if (blockLight == 0) {
                        // A block with positive BlockData emission also contributes positive block light at
                        // its own position. Avoiding getBlockData for the usual dark blocks is the main hot
                        // path win for terrain scans; sky light is still retained in the cache key.
                        LightScanCsv.State[] variants = darkStates.computeIfAbsent(material,
                                ignored -> new LightScanCsv.State[16]);
                        LightScanCsv.State cached = variants[skyLight];
                        if (cached == null) {
                            cached = new LightScanCsv.State(material.name(), "", 0, 0, skyLight);
                            variants[skyLight] = cached;
                        }
                        return cached;
                    }
                    int lightIndex = blockLight * 16 + skyLight;
                    BlockData data = snapshot.getBlockData(x, y, z);
                    LightScanCsv.State[] variants = states.computeIfAbsent(data,
                            ignored -> new LightScanCsv.State[256]);
                    LightScanCsv.State cached = variants[lightIndex];
                    if (cached == null) {
                        int emission = data.getLightEmission();
                        cached = new LightScanCsv.State(material.name(), emission > 0 ? data.getAsString() : "",
                                emission, blockLight, skyLight);
                        variants[lightIndex] = cached;
                    }
                    return cached;
                }, cancelled, current.includeLighting, sources, lighting, current.sourceMap);
    }

    private record SnapshotBatch(List<RegionChunkIndex.Position> positions,
                                 List<CompletableFuture<ChunkSnapshot>> requests) { }

    private SnapshotBatch nextBatch(Job current, Iterator<RegionChunkIndex.Position> positions) {
        checkCancelled(current);
        if (!positions.hasNext()) return null;
        List<RegionChunkIndex.Position> batch = new ArrayList<>(SNAPSHOT_BATCH_SIZE);
        while (positions.hasNext() && batch.size() < SNAPSHOT_BATCH_SIZE) batch.add(positions.next());
        return new SnapshotBatch(batch, snapshots(current, batch));
    }

    private List<CompletableFuture<ChunkSnapshot>> snapshots(Job current,
                                                              List<RegionChunkIndex.Position> positions) {
        List<CompletableFuture<ChunkSnapshot>> results = new ArrayList<>(positions.size());
        for (int ignored = 0; ignored < positions.size(); ignored++) {
            CompletableFuture<ChunkSnapshot> result = new CompletableFuture<>();
            results.add(result);
            current.pendingRequests.add(result);
        }
        if (closed || current.cancelled) {
            results.forEach(result -> result.cancel(false));
            return results;
        }
        long queued = System.nanoTime();
        plugin.getServer().getScheduler().runTask(plugin, () -> dispatch(current, positions, results, queued));
        return results;
    }

    private void dispatch(Job current, List<RegionChunkIndex.Position> positions,
                          List<CompletableFuture<ChunkSnapshot>> results, long queued) {
        if (closed || current.cancelled || !current.running() || results.getFirst().isCancelled()) {
            results.forEach(result -> result.cancel(false));
            return;
        }
        if (plugin.getServer().getWorld(current.worldId) != current.world) {
            IllegalStateException exception = new IllegalStateException("扫描世界已卸载。");
            results.forEach(result -> result.completeExceptionally(exception));
            return;
        }
        // runTask can be drained repeatedly within one tick when cached chunks load immediately.
        int tick = plugin.getServer().getCurrentTick();
        if (current.dispatchTick != tick) {
            current.dispatchTick = tick;
            current.requestsThisTick = 0;
        }
        if (current.requestsThisTick + positions.size() > MAX_REQUESTS_PER_TICK) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> dispatch(current, positions, results, queued), 1L);
            return;
        }
        current.requestsThisTick += positions.size();
        current.dispatchQueueNanos += System.nanoTime() - queued;
        current.dispatchedBatches++;
        for (int index = 0; index < positions.size(); index++) {
            requestSnapshot(current, positions.get(index), results.get(index));
        }
    }

    private void requestSnapshot(Job current, RegionChunkIndex.Position pos,
                                 CompletableFuture<ChunkSnapshot> result) {
        if (closed || current.cancelled || !current.running() || result.isCancelled()) {
            result.cancel(false);
            return;
        }
        boolean previouslyLoaded = current.world.isChunkLoaded(pos.x(), pos.z());
        try {
            long requested = System.nanoTime();
            current.world.getChunkAtAsync(pos.x(), pos.z(), false).whenComplete((chunk, error) -> {
                // Paper completes chunk loads on the main thread. Latencies of parallel requests overlap.
                current.chunkLoadNanos += System.nanoTime() - requested;
                current.completedLoads++;
                try {
                    if (error != null) result.completeExceptionally(error);
                    else if (closed || current.cancelled || !current.running() || result.isCancelled()) result.cancel(false);
                    else if (plugin.getServer().getWorld(current.worldId) != current.world) {
                        result.completeExceptionally(new IllegalStateException("扫描世界已卸载。"));
                    } else if (chunk == null) result.complete(null);
                    else {
                        long started = System.nanoTime();
                        ChunkSnapshot snapshot = chunk.getChunkSnapshot(false, false, false, true);
                        current.snapshotCopyNanos += System.nanoTime() - started;
                        current.copiedSnapshots++;
                        result.complete(snapshot);
                    }
                } catch (Exception exception) {
                    result.completeExceptionally(exception);
                } finally {
                    if (chunk != null && !previouslyLoaded && plugin.getServer().getWorld(current.worldId) == current.world) {
                        current.world.unloadChunkRequest(pos.x(), pos.z());
                    }
                }
            });
        } catch (Exception exception) {
            result.completeExceptionally(exception);
        }
    }

    private void writeMetadata(Job current, String state, Instant finished) throws IOException {
        worker.requireWorkerThread();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("schema_version", 5);
        meta.put("status", state);
        meta.put("complete", state.equals("completed") && current.skipped == 0);
        meta.put("world", current.worldName);
        meta.put("world_uuid", current.worldId.toString());
        meta.put("started_at", current.started.toString());
        meta.put("finished_at", finished == null ? null : finished.toString());
        boolean saved = current.saved != null;
        String scope = saved ? "saved_chunks" : "saved_and_loaded_chunks";
        meta.put("scope", current.requestedBounds == null ? scope : "bounded_" + scope);
        meta.put("backend", saved ? "moonrise_saved" : "paper_snapshot");
        if (saved) meta.put("skip_reasons", current.skipReasons);
        meta.put("bounds_inclusive", current.bounds);
        meta.put("candidate_chunks", current.total);
        meta.put("scanned_chunks", current.scanned);
        meta.put("skipped_chunks", current.skipped);
        meta.put("source_count", current.sources);
        meta.put("output_mode", current.includeLighting ? "sources_and_lighting" : "sources_only");
        meta.put("sources_csv", "sources.csv.gz");
        meta.put("lighting_csv", current.includeLighting ? "lighting.csv.gz" : null);
        meta.put("source_definition", (saved ? "BlockState" : "BlockData")
                + ".getLightEmission() > 0; includes natural and artificial block sources; excludes skylight and entity/dynamic lighting");
        meta.put("lighting_definition", current.includeLighting
                ? "Every block position including air and zero light; stored propagated block light and raw skylight, both 0-15. max_stored_light=max(block_light,sky_light), without time/weather skylight darkening."
                : null);
        meta.put("source_map", current.sourceMapMetadata);
        Instant measuredUntil = finished == null ? Instant.now() : finished;
        long elapsedMillis = Math.max(0, Duration.between(current.started, measuredUntil).toMillis());
        Map<String, Object> performance = new LinkedHashMap<>();
        performance.put("elapsed_ms", elapsedMillis);
        performance.put("discovery_ms", TimeUnit.NANOSECONDS.toMillis(current.discoveryNanos));
        if (saved) {
            performance.put("decode_threads", SavedChunkReader.THREADS);
            performance.put("max_saved_requests", SavedChunkReader.WINDOW);
            performance.put("saved_read_decode_stall_ms", TimeUnit.NANOSECONDS.toMillis(current.savedWaitNanos));
        } else {
            performance.put("packed_light_chunks", current.packedChunks);
            performance.put("max_snapshot_batches", current.includeLighting ? 1 : 2);
            performance.put("snapshot_batch_size", SNAPSHOT_BATCH_SIZE);
            performance.put("max_requests_per_tick", MAX_REQUESTS_PER_TICK);
            performance.put("dispatch_queue_mean_ms_per_batch", current.dispatchQueueNanos / 1e6 / Math.max(1, current.dispatchedBatches));
            performance.put("chunk_load_mean_ms_per_request", current.chunkLoadNanos / 1e6 / Math.max(1, current.completedLoads));
            performance.put("snapshot_copy_mean_ms_per_chunk", current.snapshotCopyNanos / 1e6 / Math.max(1, current.copiedSnapshots));
            performance.put("snapshot_stall_ms", TimeUnit.NANOSECONDS.toMillis(current.snapshotWaitNanos));
        }
        performance.put("scan_and_export_ms", TimeUnit.NANOSECONDS.toMillis(current.processingNanos));
        performance.put("source_map_write_ms", TimeUnit.NANOSECONDS.toMillis(current.sourceMapNanos));
        performance.put("scanned_chunks_per_second", elapsedMillis == 0 ? 0.0 : current.scanned * 1000.0 / elapsedMillis);
        meta.put("performance", performance);
        meta.put("consistency", saved
                ? "Saved chunks only. Times are chunk LastUpdate. Stored light is not recomputed. Unsaved changes may be missing; not an atomic snapshot."
                : "Per-chunk snapshots over time, not an atomic world snapshot. New chunks after discovery are not included.");
        meta.put("error", current.error);
        try (var writer = Files.newBufferedWriter(current.output.resolve("metadata.json"), StandardCharsets.UTF_8)) {
            new GsonBuilder().setPrettyPrinting().serializeNulls().create().toJson(meta, writer);
        }
    }

    private void checkCancelled(Job current) {
        if (closed || current.cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private void notice(CommandSender sender, String message) {
        plugin.getLogger().info(message);
        if (!closed) plugin.getServer().getScheduler().runTask(plugin, () -> CommandMessages.info(sender, message));
    }

    private void help(CommandSender sender) {
        CommandMessages.info(sender, "/lightscan scan <世界> [x1 z1 x2 z2 [minY maxY]] [--saved|--lighting] [--all-sources|--hide-invisible]");
        CommandMessages.info(sender, "/lightscan status | cancel；--saved 只读存档，--lighting 导出逐方块亮度。PNG 默认隐藏常见天然光源，--hide-invisible 还隐藏 LIGHT，--all-sources 显示全部。CSV 不过滤。");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERMISSION)) return List.of();
        List<String> options;
        if (args.length == 1) {
            options = List.of("scan", "status", "cancel");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("scan")) {
            options = plugin.getServer().getWorlds().stream().map(World::getName).toList();
        } else if (args.length >= 3 && args[0].equalsIgnoreCase("scan")
                && args[args.length - 1].startsWith("--")) {
            options = new ArrayList<>(List.of(LIGHTING_FLAG, SAVED_FLAG, ALL_SOURCES_FLAG, HIDE_INVISIBLE_FLAG));
            for (int index = 2; index < args.length - 1; index++) {
                String option = args[index].toLowerCase(Locale.ROOT);
                options.remove(option);
                if (option.equals(SAVED_FLAG)) options.remove(LIGHTING_FLAG);
                if (option.equals(LIGHTING_FLAG)) options.remove(SAVED_FLAG);
                if (option.equals(ALL_SOURCES_FLAG)) options.remove(HIDE_INVISIBLE_FLAG);
                if (option.equals(HIDE_INVISIBLE_FLAG)) options.remove(ALL_SOURCES_FLAG);
            }
        } else {
            options = List.of();
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        Job current = job;
        if (current != null && current.running() && current.world == event.getWorld()) current.cancel();
    }

    @Override
    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        if (job != null && job.running()) job.cancel();
        worker.close();
    }

    private static final class Job {
        final World world;
        final UUID worldId;
        final String worldName;
        final CommandSender sender;
        final ScanBounds requestedBounds;
        final ScanBounds bounds;
        final List<RegionChunkIndex.Position> loaded;
        final Path worldFolder;
        final String dimension;
        final boolean includeLighting;
        final LightSourceMap.Filter filter;
        final SavedChunkReader saved;
        final Map<String, Integer> skipReasons = new LinkedHashMap<>();
        long savedWaitNanos;
        final Instant started = Instant.now();
        final Map<String, LightScanCsv.Totals> materials = new HashMap<>();
        volatile boolean cancelled;
        final Set<CompletableFuture<?>> pendingRequests = ConcurrentHashMap.newKeySet();
        volatile LightSourceMap sourceMap;
        volatile Map<String, Object> sourceMapMetadata;
        volatile String state = "discovering";
        volatile Path output;
        volatile int total;
        volatile int scanned;
        volatile int skipped;
        volatile long sources;
        volatile long discoveryNanos;
        volatile long snapshotWaitNanos;
        // Single writer (server thread); the export worker reads these at completion or cancellation.
        int dispatchTick;
        int requestsThisTick;
        volatile long dispatchQueueNanos;
        volatile long dispatchedBatches;
        volatile long chunkLoadNanos;
        volatile long completedLoads;
        volatile long snapshotCopyNanos;
        volatile long copiedSnapshots;
        long packedChunks;
        volatile long processingNanos;
        volatile long sourceMapNanos;
        volatile String error;

        Job(World world, CommandSender sender, ScanBounds bounds, List<RegionChunkIndex.Position> loaded,
            Path worldFolder, String dimension, boolean includeLighting, LightSourceMap.Filter filter, SavedChunkReader saved) {
            this.world = world;
            this.worldId = world.getUID();
            this.worldName = world.getName();
            this.sender = sender;
            this.requestedBounds = bounds;
            this.bounds = bounds == null ? new ScanBounds(-30_000_000, world.getMinHeight(), -30_000_000,
                    30_000_000, world.getMaxHeight() - 1, 30_000_000) : bounds;
            this.loaded = loaded;
            this.worldFolder = worldFolder;
            this.dimension = dimension;
            this.includeLighting = includeLighting;
            this.filter = filter;
            this.saved = saved;
        }

        boolean running() {
            return state.equals("discovering") || state.equals("scanning");
        }

        void cancel() {
            cancelled = true;
            cancelPendingRequests();
        }

        void cancelPendingRequests() {
            pendingRequests.forEach(pending -> pending.cancel(false));
            pendingRequests.clear();
        }

        String describe() {
            String status = switch (state) {
                case "discovering" -> "枚举区块";
                case "scanning" -> cancelled ? "正在取消" : "扫描中";
                case "completed" -> "扫描完成";
                case "cancelled" -> "已取消（部分导出）";
                default -> "失败（导出不完整）";
            };
            return worldName + (saved == null ? "：" : "（存档）：") + status + "，区块 " + scanned + "/" + total + "，跳过 " + skipped
                    + "，光源 " + sources + (includeLighting ? "，含逐方块亮度" : "，仅光源/区块汇总")
                    + (output == null ? "" : "，目录 " + output)
                    + (error == null ? "" : "，错误 " + error);
        }
    }
}
