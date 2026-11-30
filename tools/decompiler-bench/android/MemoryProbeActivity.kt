package com.njlabs.showjava.jobs

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import com.njlabs.showjava.storage.InputDocument
import com.njlabs.showjava.storage.StagedInputStore
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class MemoryProbeActivity : Activity() {
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Decompiler memory probe" })
        scope.launch {
            val store = DecompileJobStore(noBackupFilesDir.resolve(DecompileService.JOBS_DIRECTORY))
            val snapshot = store.snapshot()
            Log.i("MemoryProbe", "RECOVERED phase=${snapshot.job?.phase} result=${snapshot.result?.id}")
            val fixture = intent.getStringExtra("fixture") ?: return@launch
            require(fixture.matches(Regex("[A-Za-z0-9_-]+[.](apk|jar)")))
            val engine = JobEngine.valueOf(checkNotNull(intent.getStringExtra("engine")))
            filesDir.resolve("memory-probe-retained").writeText(intent.getBooleanExtra("retained", false).toString())
            val file = filesDir.resolve(fixture)
            Log.i("MemoryProbe", "STAGE_START fixture=$fixture engine=$engine")
            val staged = StagedInputStore({ noBackupFilesDir.resolve("memory-probe-staged") })
                .stage { InputDocument(fixture, { null }, file::inputStream) }
            val id = checkNotNull(store.enqueue(staged, engine))
            Log.i("MemoryProbe", "STAGED id=$id")
            DecompileService.start(this@MemoryProbeActivity, id)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
