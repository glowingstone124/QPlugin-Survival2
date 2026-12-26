package vip.qoriginal.quantumplugin.lightscan;

import ca.spottedleaf.dataconverter.minecraft.MCDataConverter;
import ca.spottedleaf.dataconverter.minecraft.datatypes.MCTypeRegistry;
import ca.spottedleaf.dataconverter.types.Types;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** One instance per decoder thread. No live chunk, Bukkit world or mutable output is accessed here. */
final class SavedChunkDecoder {
    private static final int MIN_DATA_VERSION = 3218; // Oldest tested post-1.18 palette format.
    private static final int CURRENT = SharedConstants.getCurrentVersion().dataVersion().version();
    private static final LightScanCsv.State DARK = new LightScanCsv.State("", "", 0, 0, 0);
    private static final byte[] ZERO = new byte[2048];
    private static final byte[] FULL = new byte[2048];
    static {
        Arrays.fill(FULL, (byte) -1);
    }

    record Result(LightScanCsv.Prepared prepared, String skipReason) {
        static Result skip(String reason) {
            return new Result(null, reason);
        }
    }

    private record PaletteKey(int version, Tag data) { }
    private final Map<PaletteKey, LightScanCsv.State> cache = new HashMap<>();

    Result decode(CompoundTag tag, RegionChunkIndex.Position pos, String world, ScanBounds bounds,
                  boolean hasSky, BooleanSupplier cancelled, Predicate<String> plot) {
        if (tag == null) return Result.skip("missing");
        int version = tag.getIntOr("DataVersion", -1);
        if (version < MIN_DATA_VERSION || version > CURRENT) return Result.skip("unsupported_data_version");
        if (tag.getIntOr("xPos", Integer.MIN_VALUE) != pos.x() || tag.getIntOr("zPos", Integer.MIN_VALUE) != pos.z()) {
            throw new IllegalArgumentException("存档区块坐标不匹配: " + pos);
        }
        String status = tag.getStringOr("status", tag.getStringOr("Status", ""));
        if (!status.equals("minecraft:full") && !status.equals("full")) return Result.skip("not_full");
        int lightVersion = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
        if (!tag.contains("isLightOn") || lightVersion < 8 || lightVersion > SaveUtil.STARLIGHT_LIGHT_VERSION) {
            return Result.skip("unsupported_light");
        }
        int first = bounds.minY() >> 4;
        int count = (bounds.maxY() >> 4) - first + 1;
        byte[][] block = new byte[count][];
        byte[][] sky = new byte[count][];
        Section[] sections = new Section[count];
        ListTag saved = tag.getListOrEmpty("sections");
        for (int index = 0; index < saved.size(); index++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            CompoundTag section = saved.getCompoundOrEmpty(index);
            int slot = section.getByte("Y").orElseThrow() - first;
            if (slot < 0 || slot >= count) continue;
            if (block[slot] != null) throw new IllegalArgumentException("重复的存档区段: " + pos);
            block[slot] = layer(section, "BlockLight", SaveUtil.BLOCKLIGHT_STATE_TAG, ZERO);
            sky[slot] = hasSky ? layer(section, "SkyLight", SaveUtil.SKYLIGHT_STATE_TAG, FULL) : ZERO;
            sections[slot] = readSection(section.getCompoundOrEmpty("block_states"), version);
        }
        for (byte[] layer : block) {
            if (layer == null) return Result.skip("missing_section");
        }
        PackedLight light = new PackedLight(first * 16, block, sky);
        LightScanCsv.Volume volume = new LightScanCsv.Volume() {
            @Override public boolean checkUnlit(int y) {
                return sections[(y >> 4) - first] != null;
            }

            @Override public LightScanCsv.State state(int x, int y, int z) {
                Section section = sections[(y >> 4) - first];
                return section == null ? DARK : section.at(((y & 15) << 8) | (z << 4) | x);
            }
        };
        long updated = tag.getLong("LastUpdate").orElseThrow();
        return new Result(LightScanCsv.prepare(world, pos.x(), pos.z(), updated, bounds, volume,
                cancelled, false, plot, light), null);
    }

    // Starlight states as exposed by SWMRNibbleArray.toVanillaNibble and CraftChunk.getChunkSnapshot.
    private static byte[] layer(CompoundTag section, String name, String stateName, byte[] absent) {
        int state = section.getIntOr(stateName, 0);
        if (state == 3) return absent; // hidden
        if (state == 0 && !section.contains(name)) return absent;
        if (state == 1 && !section.contains(name)) return ZERO;
        byte[] data = section.getByteArray(name).orElse(null);
        if (state != 2 || data == null || data.length != 2048) {
            throw new IllegalArgumentException("无效的存档光照层: " + name + " state=" + state);
        }
        return data;
    }

    private record Section(LightScanCsv.State[] palette, SimpleBitStorage data) {
        LightScanCsv.State at(int index) {
            return palette[data == null ? 0 : data.get(index)];
        }
    }

    private Section readSection(CompoundTag states, int version) {
        ListTag entries = states.getListOrEmpty("palette");
        int size = entries.size();
        if (size < 1 || size > 4096) throw new IllegalArgumentException("无效的区段调色板: " + size);
        LightScanCsv.State[] palette = new LightScanCsv.State[size];
        boolean lit = false;
        for (int i = 0; i < size; i++) {
            Tag entry = entries.get(i);
            if (cache.size() >= 8192) cache.clear();
            palette[i] = cache.computeIfAbsent(new PaletteKey(version, entry), SavedChunkDecoder::readState);
            if (palette[i] != DARK) lit = true;
        }
        if (size == 1) return lit ? new Section(palette, null) : null;
        int bits = Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(size - 1));
        long[] data = states.getLongArray("data").orElseThrow();
        int perWord = Long.SIZE / bits;
        if (data.length != Math.ceilDiv(4096, perWord)) throw new IllegalArgumentException("无效的区段方块索引长度");
        return lit ? new Section(palette, new SimpleBitStorage(bits, 4096, data)) : null;
    }

    private static LightScanCsv.State readState(PaletteKey key) {
        // Convert only copies of legacy palette entries. Never data-fix a shared NBT tree in place.
        Tag data = key.data;
        if (key.version != CURRENT) {
            Object converted = MCDataConverter.convert(MCTypeRegistry.BLOCK_STATE,
                    Types.NBT.baseToGeneric(data.copy()), key.version, CURRENT);
            data = Types.NBT.genericToBase(converted);
        }
        BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, data).getOrThrow(IllegalArgumentException::new);
        String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if (state.getLightEmission() == 0) return DARK;
        String material = name.substring(name.indexOf(':') + 1).toUpperCase(Locale.ROOT);
        return new LightScanCsv.State(material, BlockStateParser.serialize(state), state.getLightEmission(), 0, 0);
    }
}
