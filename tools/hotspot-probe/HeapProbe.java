package com.njlabs.showjava.hotspotprobe;

public final class HeapProbe {
    private static final int MIB = 1 << 20;
    private static final int STRIDE = 4096;
    private static final int ARRAY_BYTES = 64 * MIB;
    private static final int ARRAY_COUNT = 10;

    public static void main(String[] args) throws InterruptedException {
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        System.out.printf("VM name=%s version=%s max_heap_bytes=%d%n",
                System.getProperty("java.vm.name"), System.getProperty("java.vm.version"), max);
        if (max < 896L * MIB) {
            throw new IllegalStateException("Unexpected VM heap ceiling: " + max);
        }

        byte[][] retained = new byte[ARRAY_COUNT][];
        long expected = 0;
        for (int array = 0; array < retained.length; array++) {
            byte[] bytes = new byte[ARRAY_BYTES];
            retained[array] = bytes;
            for (int offset = 0; offset < bytes.length; offset += STRIDE) {
                byte value = (byte) (1 + (array + offset / STRIDE) % 127);
                bytes[offset] = value;
                expected += value;
            }
        }
        long bytes = (long) ARRAY_COUNT * ARRAY_BYTES;
        System.out.printf("TOUCHED bytes=%d stride=%d used_heap_bytes=%d hold_seconds=10%n",
                bytes, STRIDE, runtime.totalMemory() - runtime.freeMemory());
        Thread.sleep(10_000);

        long actual = 0;
        for (byte[] array : retained) {
            for (int offset = 0; offset < array.length; offset += STRIDE) {
                actual += array[offset];
            }
        }
        if (expected != actual) {
            throw new IllegalStateException("Touched-page checksum changed");
        }
        System.out.printf("VERIFIED bytes=%d checksum=%d%n", bytes, actual);
    }
}
