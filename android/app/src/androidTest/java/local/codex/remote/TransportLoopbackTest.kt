package local.codex.remote

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import local.codex.remote.ui.chat.receiveFile
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

// The test APK can also instrument the 3.6.4 debug APK. No pairing is saved.
class TransportLoopbackTest {
    @Test fun encryptedRoundTrip() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("labPort"))
        val device = InstrumentationRegistry.getInstrumentation()
        val main = Handler(Looper.getMainLooper())
        val connected = CompletableDeferred<Unit>()
        val link = RemoteLink(object : RemoteLink.Listener {
            override fun onState(state: RemoteLink.State, detail: String) {
                if (state == RemoteLink.State.ONLINE) connected.complete(Unit)
            }
            override fun onEvent(event: JSONObject) {}
        })
        val port = args.getString("labPort")!!.toInt()
        val config = ConnectionConfig("ws://10.0.2.2:$port", args.getString("testToken"), args.getString("testKey"))
        val file = File.createTempFile("transport", ".txt", device.targetContext.cacheDir)
        val thread = args.getString("threadId")!!
        val installedCode = device.targetContext.run { packageManager.getPackageInfo(packageName, 0).versionCode }
        val legacy = installedCode < 76
        val wire = AttachmentTransfer.Call { method, params, callback ->
            link.request(method, params, null, false, callback)
        }
        suspend fun call(method: String, params: JSONObject): JSONObject {
            val result = CompletableDeferred<JSONObject>()
            main.post { link.call(method, params) { data, error ->
                if (error == null) result.complete(data) else result.completeExceptionally(IllegalStateException(error))
            } }
            return result.await()
        }
        fun report(row: String) {
            device.sendStatus(0, Bundle().apply { putString("stream", "LAB370 $row\n") })
        }
        try {
            runBlocking(Dispatchers.IO) {
                main.post { link.connect(config) }
                withTimeout(30000) { connected.await() }
                val status = call("remote/status", Json.of("legacy",legacy))
                if (status.has("epoch")) main.post { link.setEpoch(status.getString("epoch")) }
                repeat(args.getString("samples","5").toInt()) { round ->
                    val expected = args.getString("size","1048576").toLong()
                    if (expected > 8L * 1048576 || expected == 3L * 1048576) {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var saved = 0L
                        val started = SystemClock.elapsedRealtime()
                        java.security.DigestOutputStream(file.outputStream().buffered(131072), digest).use { stream ->
                            receiveFile(Json.of("threadId",thread,"path",args.getString("sample")),stream,{ n,_ -> saved=n },::call)
                        }
                        val ms = SystemClock.elapsedRealtime() - started
                        check(saved == expected && file.length() == expected)
                        check(digest.digest().joinToString("") { "%02x".format(it) } == args.getString("hash"))
                        report("$round down $ms")
                        return@repeat
                    }
                    val out = ByteArrayOutputStream()
                    val start = SystemClock.elapsedRealtime()
                    receiveFile(Json.of("threadId",thread,"path",args.getString("sample", "sample.txt")),out,{ _,_ -> },::call)
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val bytes = out.toByteArray()
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    check(hash == args.getString("hash") && bytes.size.toLong() == expected)
                    report("$round down $elapsed")
                    file.writeBytes(bytes)
                    val receipt = CompletableDeferred<String>()
                    val listener = object : AttachmentTransfer.Listener {
                        override fun progress(sent: Int, total: Int) {}
                        override fun done(ids: List<String>, error: String?, canceled: Boolean) {
                            if (error == null && !canceled) receipt.complete(ids.single())
                            else receipt.completeExceptionally(IllegalStateException(error))
                        }
                    }
                    val parts = listOf(AttachmentTransfer.Part("sample.txt",file,bytes.size))
                    val ctor = AttachmentTransfer::class.java.constructors.single()
                    val transfer = if (legacy) ctor.newInstance(main,wire,thread,parts,65536,true,listener)
                        else ctor.newInstance(main,wire,thread,parts,if (installedCode >= 77) 262144 else 131072,true,if (installedCode >= 79) 8 else 4,listener)
                    val sentAt = SystemClock.elapsedRealtime()
                    (transfer as AttachmentTransfer).start()
                    val id = withTimeout(120000) { receipt.await() }
                    report("$round up ${SystemClock.elapsedRealtime() - sentAt}")
                    check(call("remote/attachment/status",Json.of("uploadId",id)).getInt("received") == bytes.size)
                    call("remote/attachment/cancel",Json.of("uploadId",id))
                }
            }
        } finally {
            file.delete()
            main.post { link.connect(null) }
        }
    }
}
