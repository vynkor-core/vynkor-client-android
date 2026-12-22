package dev.vynkor.agent.agent

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The on-device speech model. It is most of the app's weight and not everyone
 * dictates, so it is downloaded when first needed instead of living in the APK.
 * The download belongs to the process: leaving the screen does not stop it.
 */
internal object SpeechModel {
    private const val TAG = "SpeechModel"

    // scripts/publish-stt-model.sh uploads exactly these files
    private const val BASE = "https://dl.vynkor.win/android/stt/zipformer-ru-int8"
    private const val DIR = "stt/zipformer-ru-int8"

    const val ENCODER = "encoder.onnx"
    const val DECODER = "decoder.onnx"
    const val JOINER = "joiner.onnx"
    const val TOKENS = "tokens.txt"

    private val FILES = mapOf(
        TOKENS to RemoteFile("$BASE/$TOKENS", 6_388, "93bbbc0bae6b78c0bbb743d4aa9fded3bb5ff3aac5f0200e3a769a5a05e0fdf6"),
        JOINER to RemoteFile("$BASE/$JOINER", 259_417, "93f2e1d12b78d53e7802f1606488c14bb3d764b15fadf5ef6c022f6ba1fa40f7"),
        DECODER to RemoteFile("$BASE/$DECODER", 2_093_080, "dcbe1ffa0211e77ca6d3a80164df13fbda3ec00e47d12b9f449f89572df12136"),
        ENCODER to RemoteFile("$BASE/$ENCODER", 70_876_638, "eb6c12fbad810d5bc3e427802e604604c69b5943a91feebc43424dd09d9ec407"),
    )
    val totalBytes: Long = FILES.values.sumOf { it.size }

    sealed interface State {
        data object Missing : State
        data class Downloading(val done: Long) : State
        data object Ready : State
        data class Failed(val noSpace: Boolean) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null

    fun file(context: Context, name: String) = File(File(context.filesDir, DIR), name)

    /** Files get their final name only after the checksum matched, so the size is enough here. */
    fun installed(context: Context): Boolean = FILES.all { (name, remote) -> file(context, name).length() == remote.size }

    @Synchronized
    fun download(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        _state.value = State.Downloading(0)
        job = scope.launch {
            try {
                var before = 0L
                for ((name, remote) in FILES) {
                    val target = file(app, name)
                    if (target.length() != remote.size) {
                        Downloader.fetch(remote, target) { if (isActive) _state.value = State.Downloading(before + it) }
                    }
                    before += remote.size
                    _state.value = State.Downloading(before)
                }
                _state.value = State.Ready
            } catch (e: IOException) {
                Log.w(TAG, "model download failed", e)
                _state.value = State.Failed(e is NoSpaceException)
            }
        }
    }

    /** Stops the download; what has arrived is kept for the next try. */
    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        _state.value = State.Missing
    }

    @Synchronized
    fun delete(context: Context) {
        cancel()
        SttEngine.get(context).unload()
        File(context.filesDir, DIR).deleteRecursively()
    }
}
