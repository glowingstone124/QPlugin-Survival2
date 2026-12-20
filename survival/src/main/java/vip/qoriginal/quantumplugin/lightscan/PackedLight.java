package vip.qoriginal.quantumplugin.lightscan;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** Read-only view of the copied light layers, never a reference to a live chunk. */
record PackedLight(int minHeight, byte[][] block, byte[][] sky) {
    private static final VarHandle ROW = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final Access ACCESS = Access.find();

    private record Access(Class<?> type, VarHandle minY, VarHandle maxY, VarHandle block, VarHandle sky) {
        static Access find() {
            try {
                Class<?> type = Class.forName("org.bukkit.craftbukkit.CraftChunkSnapshot");
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup());
                return new Access(type, lookup.findVarHandle(type, "minHeight", int.class),
                        lookup.findVarHandle(type, "maxHeight", int.class),
                        lookup.findVarHandle(type, "emitLight", byte[][].class),
                        lookup.findVarHandle(type, "skylight", byte[][].class));
            } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
                return null; // Different server, layout or access policy: use the public snapshot API.
            }
        }
    }

    static PackedLight tryRead(Object snapshot, ScanBounds bounds) {
        if (ACCESS == null || snapshot.getClass() != ACCESS.type) return null;
        int min = (int) ACCESS.minY.get(snapshot);
        int max = (int) ACCESS.maxY.get(snapshot);
        byte[][] block = (byte[][]) ACCESS.block.get(snapshot);
        byte[][] sky = (byte[][]) ACCESS.sky.get(snapshot);
        // CraftChunkSnapshot stores inclusive build limits (-64..319 in the overworld).
        if (bounds.minY() < min || bounds.maxY() > max || (min & 15) != 0 || (max & 15) != 15) return null;
        int sections = (max - min + 1) >> 4;
        if (block == null || sky == null || block.length != sections || sky.length != sections) return null;
        for (int i = 0; i < sections; i++) {
            if (block[i] == null || block[i].length != 2048 || sky[i] == null || sky[i].length != 2048) return null;
        }
        return new PackedLight(min, block, sky);
    }

    // One section is 16 x 16 rows of 16 nibbles, low X in the low nibble.
    long blockRow(int y, int z) {
        return (long) ROW.get(block[(y - minHeight) >> 4], (y & 15) * 128 + z * 8);
    }

    long skyRow(int y, int z) {
        return (long) ROW.get(sky[(y - minHeight) >> 4], (y & 15) * 128 + z * 8);
    }
}
