package com.unkis.firezone

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var btAdapter: BluetoothAdapter? = null
    private var serverSocket: BluetoothServerSocket? = null
    private val clients = CopyOnWriteArrayList<BluetoothSocket>()
    private var isHost = false

    private val APP_UUID: UUID = UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66")
    private val SERVICE_NAME = "FireZone3D"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        btAdapter = btManager.adapter

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(BTBridge(), "AndroidBT")
        webView.loadUrl("file:///android_asset/index.html")

        requestBtPermissions()
    }

    private fun requestBtPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }
    }

    private fun sendToJS(script: String) {
        runOnUiThread { webView.evaluateJavascript(script, null) }
    }

    private fun escapeJS(s: String): String =
        s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "").replace("\r", "")

    private fun handleSocket(socket: BluetoothSocket) {
        clients.add(socket)
        sendToJS("window.onBTStatus('Connected')")
        thread {
            try {
                val reader = BufferedReader(InputStreamReader(socket.inputStream))
                while (true) {
                    val line = reader.readLine() ?: break
                    sendToJS("window.onBTMessage('${escapeJS(line)}')")
                    if (isHost) {
                        broadcast(line, exclude = socket)
                    }
                }
            } catch (_: Exception) {
            } finally {
                clients.remove(socket)
                try { socket.close() } catch (_: Exception) {}
                sendToJS("window.onBTStatus('Disconnected (${clients.size} left)')")
            }
        }
    }

    private fun broadcast(msg: String, exclude: BluetoothSocket? = null) {
        val data = msg + "\n"
        clients.forEach { sock ->
            if (sock != exclude && sock.isConnected) {
                try {
                    val writer = PrintWriter(OutputStreamWriter(sock.outputStream), true)
                    writer.print(data)
                    writer.flush()
                } catch (_: Exception) {
                    clients.remove(sock)
                }
            }
        }
    }

    inner class BTBridge {
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun hostRoom(mode: String, name: String) {
            disconnect()
            isHost = true
            thread {
                try {
                    serverSocket = btAdapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, APP_UUID)
                    sendToJS("window.onBTStatus('Hosting $mode... Waiting')")
                    val maxConn = if (mode == "SQUAD") 3 else 1
                    while (clients.size < maxConn && isHost) {
                        val socket = serverSocket?.accept() ?: break
                        handleSocket(socket)
                    }
                } catch (e: Exception) {
                    sendToJS("window.onBTStatus('Host Error: ${escapeJS(e.message ?: "")}')")
                }
            }
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun joinRoom(name: String) {
            isHost = false
            val paired: Set<BluetoothDevice> = btAdapter?.bondedDevices ?: emptySet()
            if (paired.isEmpty()) {
                sendToJS("window.onBTStatus('Pair friend phone in Settings first')")
                return
            }
            val list = paired.toList()
            val names = list.map { "${it.name ?: "Device"} (${it.address})" }.toTypedArray()

            runOnUiThread {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Select Host Phone (Paired)")
                    .setItems(names) { _, which ->
                        val device = list[which]
                        sendToJS("window.onBTStatus('Connecting to ${escapeJS(device.name ?: "Host")}...')")
                        thread {
                            try {
                                btAdapter?.cancelDiscovery()
                                val socket = device.createRfcommSocketToServiceRecord(APP_UUID)
                                socket.connect()
                                handleSocket(socket)
                            } catch (e: Exception) {
                                sendToJS("window.onBTStatus('Join Failed: Host not ready')")
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun send(msg: String) {
            thread { broadcast(msg) }
        }

        @JavascriptInterface
        fun disconnect() {
            isHost = false
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
            clients.forEach { try { it.close() } catch (_: Exception) {} }
            clients.clear()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { serverSocket?.close() } catch (_: Exception) {}
        clients.forEach { try { it.close() } catch (_: Exception) {} }
    }
}
