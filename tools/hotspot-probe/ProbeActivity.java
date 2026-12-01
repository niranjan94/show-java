package com.njlabs.showjava.hotspotprobe;

import android.app.Activity;
import android.content.res.AssetManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

public final class ProbeActivity extends Activity {
    private static final String TAG = "HotspotProbe";
    private static final String LAUNCHER = "libhotspot_probe.so";
    private final Object childLock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Process child;
    private boolean destroyed;
    private TextView status;
    private final Runnable timeout = () -> {
        synchronized (childLock) {
            if (child != null && child.isAlive()) {
                Log.e(TAG, "CHILD_TIMEOUT");
                child.destroyForcibly();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setText("Preparing bundled HotSpot…");
        setContentView(status);
        Log.i(TAG, "ART pid=" + android.os.Process.myPid()
                + " max_heap_bytes=" + Runtime.getRuntime().maxMemory());
        new Thread(this::runProbe, "hotspot-probe").start();
    }

    private void runProbe() {
        Path home = null;
        try {
            home = Files.createTempDirectory(getFilesDir().toPath(), "hotspot-");
            copyAssets("hotspot", home);
            Path jar = home.resolve("heap-probe.jar");
            if (!Files.isRegularFile(home.resolve("lib/modules")) || !Files.isRegularFile(jar)) {
                throw new IOException("HotSpot module image or probe JAR is missing");
            }

            Path nativeDir = Paths.get(getApplicationInfo().nativeLibraryDir);
            Path launcher = nativeDir.resolve(LAUNCHER);
            if (!Files.isExecutable(launcher)) {
                throw new IOException("Package manager did not install the executable launcher: " + launcher);
            }
            linkLibraries(home, nativeDir);
            Log.i(TAG, "NATIVE executable=" + launcher);
            ProcessBuilder builder = new ProcessBuilder(launcher.toString(),
                    Integer.toString(android.os.Process.myPid()), nativeDir.toString(),
                    home.toString(), jar.toString());
            builder.directory(home.toFile());
            builder.redirectErrorStream(true);
            Map<String, String> environment = builder.environment();
            environment.put("JAVA_HOME", home.toString());
            environment.put("HOME", home.toString());
            environment.put("TMPDIR", home.toString());
            environment.put("LD_LIBRARY_PATH", nativeDir.toString());
            environment.remove("JAVA_TOOL_OPTIONS");
            environment.remove("_JAVA_OPTIONS");
            environment.remove("JDK_JAVA_OPTIONS");

            Process process;
            synchronized (childLock) {
                if (destroyed) {
                    return;
                }
                process = builder.start();
                child = process;
                handler.postDelayed(timeout, 60_000);
            }
            runOnUiThread(() -> status.setText("Running bundled HotSpot…"));
            process.getOutputStream().close();
            try (BufferedReader output = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = output.readLine()) != null) {
                    Log.i(TAG, "CHILD " + line);
                }
            }
            int exitCode = process.waitFor();
            Log.i(TAG, "CHILD_EXIT status=" + exitCode);
            runOnUiThread(() -> status.setText(exitCode == 0
                    ? "HotSpot verified 640 MiB of touched Java heap." : "HotSpot exited with status " + exitCode));
        } catch (IOException | InterruptedException | RuntimeException failure) {
            Log.e(TAG, "PROBE_FAILED", failure);
            runOnUiThread(() -> status.setText("HotSpot probe failed. See Logcat."));
        } finally {
            stopChild();
            if (home != null) {
                try {
                    deleteTree(home);
                } catch (IOException failure) {
                    Log.w(TAG, "Could not remove the probe runtime", failure);
                }
            }
        }
    }

    private void copyAssets(String name, Path output) throws IOException {
        AssetManager assets = getAssets();
        String[] children = assets.list(name);
        if (children != null && children.length > 0) {
            Files.createDirectories(output);
            for (String childName : children) {
                copyAssets(name + "/" + childName, output.resolve(childName));
            }
        } else {
            try (InputStream data = assets.open(name, AssetManager.ACCESS_STREAMING)) {
                Files.copy(data, output);
            }
        }
    }

    private static void linkLibraries(Path home, Path nativeDir) throws IOException {
        try (DirectoryStream<Path> libraries = Files.newDirectoryStream(nativeDir, "lib*.so")) {
            for (Path library : libraries) {
                Path name = library.getFileName();
                if (!name.toString().equals(LAUNCHER)) {
                    Files.createSymbolicLink(home.resolve("lib").resolve(name), library);
                }
            }
        }
        Path server = Files.createDirectories(home.resolve("lib/server"));
        Files.createSymbolicLink(server.resolve("libjvm.so"), nativeDir.resolve("libjvm.so"));
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> contents = Files.newDirectoryStream(path)) {
                for (Path childPath : contents) {
                    deleteTree(childPath);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private void stopChild() {
        synchronized (childLock) {
            handler.removeCallbacks(timeout);
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    @Override
    protected void onDestroy() {
        synchronized (childLock) {
            destroyed = true;
            stopChild();
        }
        super.onDestroy();
    }
}
