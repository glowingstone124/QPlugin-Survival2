package vip.qoriginal.quantumplugin.lightscan;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/** Pure snapshot processing, kept independent of Bukkit for reproducible export tests. */
public final class LightScanCsv {
    public static final String SOURCES_HEADER = "world,x,y,z,chunk_x,chunk_z,material,block_data,emission,block_light,sky_light,capture_full_time\n";
    public static final String LIGHTING_HEADER = "world,x,y,z,chunk_x,chunk_z,material,emission,block_light,sky_light,max_stored_light,capture_full_time\n";
    public static final String CHUNKS_HEADER = "world,chunk_x,chunk_z,center_x,center_z,min_x,max_x,min_y,max_y,min_z,max_z,scanned_blocks,source_count,emission_sum,max_emission,capture_full_time,block_light_sum,sky_light_sum,max_block_light,max_sky_light"
            + histogramHeader("block_light") + histogramHeader("sky_light") + "\n";
    public static final String MATERIALS_HEADER = "material,source_count,emission_sum\n";

    public record State(String material, String data, int emission, int blockLight, int skyLight) { }
    public record Totals(long sources, long emission) { }
    public record Result(String sourcesCsv, String lightingCsv, String chunkCsv, long sources, Map<String, Totals> materials) { }
    public record Summary(String chunkCsv, long sources, Map<String, Totals> materials) { }

    public interface Volume {
        State state(int x, int y, int z);

        // A saved palette can contain emitters even when its saved light layer is stale.
        default boolean checkUnlit(int y) {
            return false;
        }
    }

    @FunctionalInterface
    public interface SourceConsumer {
        default boolean includes(String material) {
            return true;
        }

        void accept(int x, int z, int emission);
    }

    private LightScanCsv() { }

    public static Result scan(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                              Volume volume, BooleanSupplier cancelled) {
        return scan(world, chunkX, chunkZ, captureTime, bounds, volume, cancelled, true);
    }

    public static Result scan(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                              Volume volume, BooleanSupplier cancelled, boolean includeLighting) {
        var sources = new StringWriter();
        var lighting = includeLighting ? new StringWriter() : null;
        try {
            Summary summary = scanTo(world, chunkX, chunkZ, captureTime, bounds, volume, cancelled, includeLighting,
                    sources, lighting, (x, z, emission) -> { });
            return new Result(sources.toString(), lighting == null ? "" : lighting.toString(), summary.chunkCsv(),
                    summary.sources(), summary.materials());
        } catch (IOException exception) {
            // StringWriter never throws, but keep the streaming implementation's checked contract honest.
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * Scans one complete chunk and commits its rows only after calculation succeeds. Rows are retained in
     * bounded segments, avoiding the former multi-megabyte StringBuilder plus String copy on every chunk.
     */
    public static Summary scanTo(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                                 Volume volume, BooleanSupplier cancelled, Writer sourcesWriter,
                                 Writer lightingWriter, SourceConsumer sourceConsumer) throws IOException {
        return scanTo(world, chunkX, chunkZ, captureTime, bounds, volume, cancelled, true, sourcesWriter,
                lightingWriter, sourceConsumer);
    }

    public static Summary scanTo(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                                 Volume volume, BooleanSupplier cancelled, boolean includeLighting,
                                 Writer sourcesWriter, Writer lightingWriter, SourceConsumer sourceConsumer)
            throws IOException {
        return scanTo(world, chunkX, chunkZ, captureTime, bounds, volume, cancelled, includeLighting,
                sourcesWriter, lightingWriter, sourceConsumer, null);
    }

    static Summary scanTo(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                          Volume volume, BooleanSupplier cancelled, boolean includeLighting,
                          Writer sourcesWriter, Writer lightingWriter, SourceConsumer sourceConsumer,
                          PackedLight packed) throws IOException {
        Objects.requireNonNull(sourcesWriter);
        if (includeLighting) Objects.requireNonNull(lightingWriter);
        return prepare(world, chunkX, chunkZ, captureTime, bounds, volume, cancelled, includeLighting,
                sourceConsumer::includes, packed).commit(sourcesWriter, lightingWriter, sourceConsumer);
    }

    record Prepared(Summary summary, SegmentedRows rows, SegmentedRows lighting, SourcePoints points) {
        Summary commit(Writer sourcesWriter, Writer lightingWriter, SourceConsumer sourceConsumer) throws IOException {
            rows.writeTo(sourcesWriter);
            if (lighting != null) lighting.writeTo(lightingWriter);
            points.forEach(sourceConsumer);
            return summary;
        }
    }

    static Prepared prepare(String world, int chunkX, int chunkZ, long captureTime, ScanBounds bounds,
                            Volume volume, BooleanSupplier cancelled, boolean includeLighting,
                            Predicate<String> plot, PackedLight packed) {
        if (includeLighting) packed = null; // Every material is needed for the per-block CSV.
        Objects.requireNonNull(world);
        Objects.requireNonNull(bounds);
        Objects.requireNonNull(volume);
        Objects.requireNonNull(cancelled);
        Objects.requireNonNull(plot);
        int minX = Math.max(bounds.minX(), chunkX * 16);
        int maxX = Math.min(bounds.maxX(), chunkX * 16 + 15);
        int minZ = Math.max(bounds.minZ(), chunkZ * 16);
        int maxZ = Math.min(bounds.maxZ(), chunkZ * 16 + 15);
        int chunkBlockX = chunkX * 16;
        int chunkBlockZ = chunkZ * 16;
        SegmentedRows rows = new SegmentedRows();
        SegmentedRows lighting = includeLighting ? new SegmentedRows() : null;
        SourcePoints sourcePoints = new SourcePoints();
        Map<String, MutableTotals> materialTotals = new HashMap<>();
        Map<String, String> csvCells = new HashMap<>();
        String lastMaterial = null;
        String lastMaterialCell = null;
        String lastData = null;
        String lastDataCell = null;
        long sources = 0;
        long emission = 0;
        int maxEmission = 0;
        long blockLightSum = 0;
        long skyLightSum = 0;
        int maxBlockLight = 0;
        int maxSkyLight = 0;
        long[] blockHistogram = new long[16];
        long[] skyHistogram = new long[16];
        String prefix = cell(world) + ",";
        for (int y = bounds.minY(); y <= bounds.maxY(); y++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            boolean checkUnlit = volume.checkUnlit(y);
            for (int z = minZ; z <= maxZ; z++) {
                long blockRow = 0;
                long skyRow = 0;
                if (packed != null) {
                    blockRow = packed.blockRow(y, z - chunkBlockZ);
                    skyRow = packed.skyRow(y, z - chunkBlockZ);
                    if (!checkUnlit && blockRow == 0 && (skyRow == 0 || skyRow == -1L)) {
                        int width = maxX - minX + 1;
                        int sky = skyRow == 0 ? 0 : 15;
                        blockHistogram[0] += width;
                        skyHistogram[sky] += width;
                        skyLightSum += (long) sky * width;
                        maxSkyLight = Math.max(maxSkyLight, sky);
                        continue;
                    }
                }
                for (int x = minX; x <= maxX; x++) {
                    int shift = (x - chunkBlockX) * 4;
                    if (packed != null && !checkUnlit && ((blockRow >>> shift) & 15) == 0) {
                        int sky = (int) (skyRow >>> shift) & 15;
                        blockHistogram[0]++;
                        skyHistogram[sky]++;
                        skyLightSum += sky;
                        maxSkyLight = Math.max(maxSkyLight, sky);
                        continue;
                    }
                    State state = volume.state(x - chunkBlockX, y, z - chunkBlockZ);
                    int blockLight = packed == null ? state.blockLight() : (int) (blockRow >>> shift) & 15;
                    int skyLight = packed == null ? state.skyLight() : (int) (skyRow >>> shift) & 15;
                    int sourceEmission = state.emission();
                    blockLightSum += blockLight;
                    skyLightSum += skyLight;
                    maxBlockLight = Math.max(maxBlockLight, blockLight);
                    maxSkyLight = Math.max(maxSkyLight, skyLight);
                    blockHistogram[blockLight]++;
                    skyHistogram[skyLight]++;
                    String material = null;
                    if (includeLighting) {
                        material = state.material();
                        if (!material.equals(lastMaterial)) {
                            lastMaterial = material;
                            lastMaterialCell = csvCells.computeIfAbsent(material, LightScanCsv::cell);
                        }
                        lighting.append(prefix).append(x).append(',').append(y).append(',').append(z).append(',')
                                .append(chunkX).append(',').append(chunkZ).append(',')
                                .append(lastMaterialCell).append(',')
                                .append(sourceEmission).append(',').append(blockLight).append(',').append(skyLight).append(',')
                                .append(Math.max(blockLight, skyLight)).append(',').append(captureTime).endRow();
                    }
                    if (sourceEmission <= 0) continue;
                    if (!includeLighting) {
                        material = state.material();
                        if (!material.equals(lastMaterial)) {
                            lastMaterial = material;
                            lastMaterialCell = csvCells.computeIfAbsent(material, LightScanCsv::cell);
                        }
                    }
                    sources++;
                    emission += sourceEmission;
                    maxEmission = Math.max(maxEmission, sourceEmission);
                    MutableTotals totals = materialTotals.get(material);
                    if (totals == null) {
                        totals = new MutableTotals();
                        materialTotals.put(material, totals);
                    }
                    totals.sources++;
                    totals.emission += sourceEmission;
                    String data = state.data();
                    if (!data.equals(lastData)) {
                        lastData = data;
                        lastDataCell = csvCells.computeIfAbsent(data, LightScanCsv::cell);
                    }
                    if (plot.test(material)) sourcePoints.add(x, z, sourceEmission);
                    rows.append(prefix).append(x).append(',').append(y).append(',').append(z).append(',')
                            .append(chunkX).append(',').append(chunkZ).append(',')
                            .append(lastMaterialCell).append(',')
                            .append(lastDataCell).append(',')
                            .append(sourceEmission).append(',').append(blockLight).append(',').append(skyLight).append(',')
                            .append(captureTime).endRow();
                }
            }
        }
        long blocks = (long) (maxX - minX + 1) * (maxZ - minZ + 1) * (bounds.maxY() - bounds.minY() + 1);
        String chunkRow = prefix + chunkX + "," + chunkZ + "," + (chunkX * 16 + 7.5) + "," + (chunkZ * 16 + 7.5)
                + "," + minX + "," + maxX + "," + bounds.minY() + "," + bounds.maxY() + "," + minZ + "," + maxZ
                + "," + blocks + "," + sources + "," + emission + "," + maxEmission + "," + captureTime
                + "," + blockLightSum + "," + skyLightSum + "," + maxBlockLight + "," + maxSkyLight
                + histogramValues(blockHistogram) + histogramValues(skyHistogram) + "\n";
        if (cancelled.getAsBoolean()) throw new CancellationException();
        Map<String, Totals> materials = new HashMap<>(materialTotals.size());
        for (var entry : materialTotals.entrySet()) {
            MutableTotals totals = entry.getValue();
            materials.put(entry.getKey(), new Totals(totals.sources, totals.emission));
        }
        return new Prepared(new Summary(chunkRow, sources, materials), rows, lighting, sourcePoints);
    }

    public static Writer openLighting(Path path) throws IOException {
        return openGzip(path);
    }

    /** Opens a UTF-8 CSV writer backed by a fast, buffered gzip stream. */
    public static Writer openGzip(Path path) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new FastGzipOutputStream(Files.newOutputStream(path), 65536),
                StandardCharsets.UTF_8), 65536);
    }

    private static String histogramHeader(String prefix) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 16; i++) result.append(',').append(prefix).append('_').append(i);
        return result.toString();
    }

    private static String histogramValues(long[] histogram) {
        StringBuilder result = new StringBuilder();
        for (long count : histogram) result.append(',').append(count);
        return result.toString();
    }

    public static Totals add(Totals a, Totals b) {
        return new Totals(a.sources() + b.sources(), a.emission() + b.emission());
    }

    public static void writeMaterials(Writer writer, Map<String, Totals> materials) throws IOException {
        writer.write(MATERIALS_HEADER);
        for (var entry : new TreeMap<>(materials).entrySet()) {
            writer.write(cell(entry.getKey()) + "," + entry.getValue().sources() + "," + entry.getValue().emission() + "\n");
        }
    }

    public static String cell(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static final class MutableTotals {
        private long sources;
        private long emission;
    }

    private static final class FastGzipOutputStream extends GZIPOutputStream {
        FastGzipOutputStream(OutputStream output, int size) throws IOException {
            super(output, size);
            def.setLevel(Deflater.BEST_SPEED);
        }
    }

    private static final class SegmentedRows {
        private static final int SEGMENT_CHARS = 64 * 1024;
        private static final int COPY_CHARS = 8 * 1024;
        private final List<StringBuilder> segments = new ArrayList<>();
        private StringBuilder current = new StringBuilder(1024);

        SegmentedRows append(String value) {
            current.append(value);
            return this;
        }

        SegmentedRows append(char value) {
            current.append(value);
            return this;
        }

        SegmentedRows append(int value) {
            current.append(value);
            return this;
        }

        SegmentedRows append(long value) {
            current.append(value);
            return this;
        }

        void endRow() {
            current.append('\n');
            if (current.length() >= SEGMENT_CHARS) {
                segments.add(current);
                current = new StringBuilder(SEGMENT_CHARS + 256);
            }
        }

        void writeTo(Writer writer) throws IOException {
            if (segments.isEmpty() && current.length() <= COPY_CHARS) {
                if (!current.isEmpty()) writer.write(current.toString());
                return;
            }
            char[] buffer = new char[COPY_CHARS];
            for (StringBuilder segment : segments) writeSegment(writer, segment, buffer);
            writeSegment(writer, current, buffer);
        }

        private static void writeSegment(Writer writer, StringBuilder segment, char[] buffer) throws IOException {
            for (int offset = 0; offset < segment.length(); offset += buffer.length) {
                int length = Math.min(buffer.length, segment.length() - offset);
                segment.getChars(offset, offset + length, buffer, 0);
                writer.write(buffer, 0, length);
            }
        }
    }

    private static final class SourcePoints {
        private int[] x = new int[64];
        private int[] z = new int[64];
        private byte[] emission = new byte[64];
        private int size;

        void add(int sourceX, int sourceZ, int sourceEmission) {
            if (size == x.length) {
                int capacity = Math.multiplyExact(size, 2);
                x = Arrays.copyOf(x, capacity);
                z = Arrays.copyOf(z, capacity);
                emission = Arrays.copyOf(emission, capacity);
            }
            x[size] = sourceX;
            z[size] = sourceZ;
            emission[size] = (byte) sourceEmission;
            size++;
        }

        void forEach(SourceConsumer consumer) {
            for (int i = 0; i < size; i++) consumer.accept(x[i], z[i], Byte.toUnsignedInt(emission[i]));
        }
    }
}
