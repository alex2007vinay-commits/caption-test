package com.whispercppdemo

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) { TestScreen() }
            }
        }
    }
}

@Composable
fun TestScreen() {
    val ctx = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val modelFile = remember { File(ctx.filesDir, "model.bin") }

    var modelInfo by remember {
        mutableStateOf(if (modelFile.exists()) "Model ready (${modelFile.length() / 1_000_000} MB)" else "No model yet")
    }
    var videoUriStr by rememberSaveable { mutableStateOf<String?>(null) }
    val videoUri: Uri? = videoUriStr?.let { Uri.parse(it) }
    var videoName by rememberSaveable { mutableStateOf("No video picked") }
    var maxSec by rememberSaveable { mutableStateOf("60") }
    var status by rememberSaveable { mutableStateOf("Idle") }
    var result by rememberSaveable { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }

    // Keep the screen on while working so Android does not throttle the CPU.
    LaunchedEffect(running) { view.keepScreenOn = running }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                running = true
                status = "Copying model..."
                try {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)!!.use { input ->
                            modelFile.outputStream().use { out -> input.copyTo(out) }
                        }
                    }
                    modelInfo = "Model ready (${modelFile.length() / 1_000_000} MB)"
                    status = "Idle"
                } catch (e: Throwable) {
                    status = "Model copy failed: ${e.message}"
                }
                running = false
            }
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { }
            videoUriStr = uri.toString()
            videoName = nameOf(ctx, uri)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Caption speed test", style = MaterialTheme.typography.headlineSmall)
        Text("Runs whisper.cpp on this phone and measures how fast it is.")

        Button(onClick = { modelPicker.launch(arrayOf("*/*")) }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
            Text("1. Pick whisper model (.bin)")
        }
        Text(modelInfo)

        Button(onClick = { videoPicker.launch(arrayOf("video/*", "audio/*")) }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
            Text("2. Pick a video")
        }
        Text(videoName)

        OutlinedTextField(
            value = maxSec,
            onValueChange = { maxSec = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text("Seconds of video to caption") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Button(
            onClick = {
                val uri = videoUri ?: return@Button
                scope.launch {
                    running = true
                    result = ""
                    try {
                        val limit = (maxSec.toIntOrNull() ?: 60).coerceAtLeast(1)
                        val t0 = SystemClock.elapsedRealtime()

                        status = "Decoding audio..."
                        val audio = withContext(Dispatchers.Default) { AudioDecoder.decode(ctx, uri, limit) }
                        val t1 = SystemClock.elapsedRealtime()
                        val audioSec = audio.size / 16000.0

                        status = "Loading model..."
                        val wc = withContext(Dispatchers.IO) {
                            WhisperContext.createContextFromFile(modelFile.absolutePath)
                        }
                        val t2 = SystemClock.elapsedRealtime()

                        status = "Captioning %.0f seconds of audio... keep the app open".format(audioSec)
                        val text = wc.transcribeData(audio)
                        val t3 = SystemClock.elapsedRealtime()
                        wc.release()

                        val whisperSec = (t3 - t2) / 1000.0
                        val sysInfo = withContext(Dispatchers.IO) { WhisperContext.getSystemInfo() }
                        result = buildString {
                            appendLine("Audio length: %.1f s".format(audioSec))
                            appendLine("Decode time: %.1f s".format((t1 - t0) / 1000.0))
                            appendLine("Model load: %.1f s".format((t2 - t1) / 1000.0))
                            appendLine("Caption time: %.1f s".format(whisperSec))
                            appendLine("Speed: %.2fx audio length (lower is faster)".format(whisperSec / audioSec))
                            appendLine("System: $sysInfo")
                            appendLine()
                            append(text)
                        }
                        status = "Done"
                    } catch (e: Throwable) {
                        status = "Failed"
                        result = "Error: ${e.javaClass.simpleName}: ${e.message}"
                    }
                    running = false
                }
            },
            enabled = !running && videoUri != null && modelFile.exists(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("3. Run caption test") }

        Text("Status: $status")
        SelectionContainer { Text(result) }
    }
}

private fun nameOf(ctx: Context, uri: Uri): String {
    val fromProvider = ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (c.moveToFirst() && i >= 0) c.getString(i) else null
    }
    return fromProvider ?: uri.lastPathSegment ?: "file"
}

/** Streams linear resampling of mono float audio down to 16 kHz. */
class Resampler(srcRate: Int) {
    private var step = srcRate / 16000.0
    private var pos = 0.0
    private var prev = 0f
    private var buf = FloatArray(16000 * 60)
    var size = 0
        private set

    fun setRate(rate: Int) { step = rate / 16000.0 }

    fun feed(c: FloatArray, n: Int) {
        if (n == 0) return
        while (true) {
            val i = Math.floor(pos).toInt()
            if (i + 1 >= n) break
            val a = if (i < 0) prev else c[i]
            val b = c[i + 1]
            val f = (pos - i).toFloat()
            add(a + (b - a) * f)
            pos += step
        }
        pos -= n
        prev = c[n - 1]
    }

    private fun add(v: Float) {
        if (size == buf.size) buf = buf.copyOf(buf.size * 2)
        buf[size++] = v
    }

    fun result(max: Int): FloatArray = buf.copyOf(minOf(size, max))
}

object AudioDecoder {
    /** Decodes the first audio track of [uri] to 16 kHz mono floats, up to [maxSeconds]. */
    fun decode(ctx: Context, uri: Uri, maxSeconds: Int): FloatArray {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var track = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                track = i
                fmt = f
                break
            }
        }
        if (track < 0 || fmt == null) {
            ex.release()
            throw IllegalStateException("No audio track in this file")
        }
        ex.selectTrack(track)

        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val resampler = Resampler(rate)
        val maxOut = maxSeconds * 16000

        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone && resampler.size < maxOut) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val frames = sb.remaining() / channels
                    val mono = FloatArray(frames)
                    for (f in 0 until frames) {
                        var s = 0f
                        for (c in 0 until channels) s += sb.get(f * channels + c)
                        mono[f] = s / channels / 32768f
                    }
                    resampler.feed(mono, frames)
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = codec.outputFormat
                    channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val nr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (nr != rate) {
                        rate = nr
                        resampler.setRate(nr)
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            ex.release()
        }
        return resampler.result(maxOut)
    }
}
