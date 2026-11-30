#!/usr/bin/env python3
import argparse
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
APP = "app/src/modern"
JOBS = APP + "/kotlin/com/njlabs/showjava/jobs"
DECOMPILER = "decompiler/src/main/kotlin/com/njlabs/showjava/decompiler"
VINEFLOWER = "decompiler/vineflower"
REPO = HERE.parents[2]


def replace(root, filename, old, new):
    path = root / filename
    source = path.read_text(encoding="utf-8")
    if source.count(old) != 1:
        raise ValueError(f"{filename} needs exactly one occurrence of {old!r}")
    path.write_text(source.replace(old, new), encoding="utf-8")


def prepare(root, revision, normal_heap, minified, jadx_fallback_zip):
    root.mkdir()
    with subprocess.Popen(["git", "-C", REPO, "archive", revision], stdout=subprocess.PIPE) as archive:
        subprocess.run(["tar", "-x", "-C", root], stdin=archive.stdout, check=True)
        archive.stdout.close()
        if archive.wait() != 0:
            raise RuntimeError(f"Could not archive {revision}")
    (root / "benchmark-revision.txt").write_text(subprocess.check_output(
        ["git", "-C", REPO, "rev-parse", revision], text=True))

    replace(root, APP + "/AndroidManifest.xml", "        <service\n",
            '        <activity android:name=".jobs.MemoryProbeActivity" android:exported="true" />\n        <service\n')
    if normal_heap:
        replace(root, APP + "/AndroidManifest.xml", 'android:largeHeap="true"', 'android:largeHeap="false"')
    replace(root, "app/build.gradle", "    implementation project(':decompiler')",
            "    implementation project(':decompiler')\n    implementation project(':decompiler:vineflower')")
    if minified:
        replace(root, "app/build.gradle", "        release {\n", """        release {
            debuggable = true
            signingConfig = signingConfigs.debug
""")
        replace(root, "app/build.gradle", "            shrinkResources = true\n",
                "            shrinkResources = true\n            proguardFiles 'memory-probe.pro'\n")
        (root / "app/memory-probe.pro").write_text(
            "-keep class com.njlabs.showjava.jobs.MemoryProbeActivity { *; }\n"
            "-keep class org.jetbrains.java.decompiler.MemoryProbe { *; }\n")
    shutil.copyfile(HERE / "MemoryProbeActivity.kt", root / JOBS / "MemoryProbeActivity.kt")
    probe = root / VINEFLOWER / "src/main/java/org/jetbrains/java/decompiler/MemoryProbe.java"
    probe.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(HERE / "MemoryProbe.java", probe)

    service = JOBS + "/DecompileService.kt"
    replace(root, service, "import kotlinx.coroutines.CoroutineScope",
            "import kotlinx.coroutines.CoroutineScope\nimport org.jetbrains.java.decompiler.MemoryProbe")
    replace(root, service, "                    engine.decompile(DecompilerRequest(input, format, sources, work))",
            """                    val sampler = MemoryProbe.start(filesDir.resolve("memory-probe-retained").readText().toBoolean())
                    try {
                        val count = engine.decompile(DecompilerRequest(input, format, sources, work))
                        Log.i("MemoryProbe", "ENGINE_RETURNED count=$count")
                        count
                    } finally {
                        sampler.interrupt()
                    }""")
    replace(root, JOBS + "/DecompileJobStore.kt", "                    write(JobSnapshot(current.copy(phase = phase), result ?: state.result))",
            """                    write(JobSnapshot(current.copy(phase = phase), result ?: state.result))
                    Log.i("MemoryProbe", "TERMINAL phase=$phase id=$id count=${result?.fileCount}")""")

    jadx = DECOMPILER + "/JadxEngine.kt"
    replace(root, jadx, "import org.w3c.dom.Document",
            "import org.jetbrains.java.decompiler.MemoryProbe\nimport org.w3c.dom.Document")
    replace(root, jadx, """            jadx.load()
            for (javaClass in jadx.classes) {
                output.write(javaClass.`package`, javaClass.name, javaClass.code)
            }
        }
        output.finish()""", """            jadx.load()
            MemoryProbe.mark("LOADED", jadx)
            val classes = jadx.classes
            MemoryProbe.mark("INDEXED", null)
            for ((index, javaClass) in classes.withIndex()) {
                output.write(javaClass.`package`, javaClass.name, javaClass.code)
                if (index == 0) MemoryProbe.mark("FIRST_SOURCE", null)
            }
            MemoryProbe.mark("LAST_SOURCE", jadx)
        }
        MemoryProbe.mark("CLOSED", null)
        output.finish()""")
    if jadx_fallback_zip:
        replace(root, jadx, "            val legacyZip = Build.VERSION.SDK_INT < 35",
                "            val legacyZip = Build.VERSION.SDK_INT < 35 || format == InputFormat.APK")

    vineflower = DECOMPILER + "/VineflowerEngine.kt"
    replace(root, vineflower, "import org.jetbrains.java.decompiler.main.Fernflower",
            "import org.jetbrains.java.decompiler.MemoryProbe\nimport org.jetbrains.java.decompiler.main.Fernflower")
    replace(root, vineflower, "        val logger = ErrorLogger()", "        val logger = ErrorLogger()\n        val saver = SourceSaver(output)")
    replace(root, vineflower, "            SourceSaver(output),", "            saver,")
    replace(root, vineflower, """            engine.addSource(request.input.absoluteFile)
            engine.decompileContext()""", """            engine.addSource(request.input.absoluteFile)
            MemoryProbe.mark("SOURCE_ADDED", null)
            engine.decompileContext()
            MemoryProbe.mark("LAST_SOURCE", engine)""")
    replace(root, vineflower, "            engine.clearContext()", """            engine.clearContext()
            MemoryProbe.mark("CLOSED", null)""")
    replace(root, vineflower, "    private class SourceSaver(private val output: SourceOutput) : IResultSaver {",
            """    private class SourceSaver(private val output: SourceOutput) : IResultSaver {
        private var firstSource = true""")
    replace(root, vineflower, "                output.write(packageName, className, content)",
            """                output.write(packageName, className, content)
                if (firstSource) {
                    firstSource = false
                    MemoryProbe.mark("FIRST_SOURCE", null)
                }""")
    gradle = VINEFLOWER + "/build.gradle"
    replace(root, gradle, "        patchSourceEmission(root)\n", """        patchSourceEmission(root)
        patch(root, 'main/Fernflower.java', [
            ('    classProcessor.loadClasses(helper);'): '''    classProcessor.loadClasses(helper);
    org.jetbrains.java.decompiler.MemoryProbe.mark("LOADED", this);''',
        ])
""")
    replace(root, gradle, "    try (sink) {\n      for (final ClassContext",
            """    try (sink) {
      org.jetbrains.java.decompiler.MemoryProbe.mark("PREPROCESS_START", null);
      for (final ClassContext""")
    replace(root, gradle, "      futures.clear();\n", """      futures.clear();
      org.jetbrains.java.decompiler.MemoryProbe.mark("PREPROCESS_DONE", toDump);
""")


def main():
    parser = argparse.ArgumentParser(description="Create a disposable Show Java build with memory markers.")
    parser.add_argument("output", type=Path, help="new directory for the disposable project")
    parser.add_argument("--revision", default="HEAD")
    parser.add_argument("--normal-heap", action="store_true", help="disable Android's largeHeap request")
    parser.add_argument("--minified", action="store_true", help="make the minified release debuggable and debug-signed")
    parser.add_argument("--jadx-fallback-zip", action="store_true", help="force the existing fallback ZIP reader for APKs")
    args = parser.parse_args()
    output = args.output.resolve()
    if output.is_relative_to(REPO) or output.exists():
        parser.error("output must be a new directory outside the repository")
    prepare(output, args.revision, args.normal_heap, args.minified, args.jadx_fallback_zip)


if __name__ == "__main__":
    main()
