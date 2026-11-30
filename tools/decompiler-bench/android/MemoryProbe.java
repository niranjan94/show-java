package org.jetbrains.java.decompiler;

import java.lang.ref.Reference;

public final class MemoryProbe {
  private static boolean retained;

  public static Thread start(boolean measureRetained) {
    retained = measureRetained;
    mark("ENGINE_START", null);
    Thread sampler = new Thread(() -> {
      try {
        while (true) {
          Thread.sleep(500);
          mark("MANAGED_SAMPLE", null);
        }
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      } catch (OutOfMemoryError exhausted) {
        // Let the decompilation thread handle heap exhaustion.
      }
    }, "MemoryProbe");
    sampler.setDaemon(true);
    sampler.start();
    return sampler;
  }

  public static void mark(String stage, Object liveGraph) {
    Runtime runtime = Runtime.getRuntime();
    long used = runtime.totalMemory() - runtime.freeMemory();
    System.out.println("MemoryProbe " + stage + " used=" + used + " max=" + runtime.maxMemory());
    if (retained && liveGraph != null) {
      runtime.gc();
      System.out.println("MemoryProbe " + stage + "_GC used=" + (runtime.totalMemory() - runtime.freeMemory()));
      Reference.reachabilityFence(liveGraph);
    }
  }
}
