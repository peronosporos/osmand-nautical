package net.osmand.plus.plugins.nautical.server

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.*
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.NauticalPlugin
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Minimal HTTP server that mirrors live telemetry to a berth-side display.
 *
 * Threat model (EB18-02): the socket binds all interfaces by design (the
 * whole point is reading the dashboard from another device on the same
 * boat/LAN) and the traffic is plain HTTP, so confidentiality against a
 * hostile MITM network is explicitly out of scope. What IS in scope:
 * casual reading by other devices on the LAN. Every request must therefore
 * carry this server's access token as a ?token= query parameter; the token
 * is generated once, persisted, and travels inside the URL that
 * getServerUrl() hands to the HUD for display.
 */
class NauticalRemoteServer(
    private val app: OsmandApplication,
    val port: Int = 8080
) {
    private val log = PlatformUtil.getLog(NauticalRemoteServer::class.java)
    private var serverSocket: ServerSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    var isRunning = false
        private set

    private val accessToken: String by lazy {
        val prop = app.settings.getCustomRenderProperty("nauticalRemoteAccessToken", "")
        val existing = prop.get()
        if (existing.length >= 16) {
            existing
        } else {
            val token = java.util.UUID.randomUUID().toString().replace("-", "")
            prop.set(token)
            token
        }
    }

    fun start() {
        if (isRunning) return
        try {
            val server = ServerSocket(port)
            serverSocket = server
            isRunning = true
            log.info("Nautical Remote Server started on port $port")

            scope.launch {
                while (isRunning && !server.isClosed) {
                    try {
                        val clientSocket = server.accept()
                        launch {
                            handleClient(clientSocket)
                        }
                    } catch (e: Exception) {
                        if (!isRunning || server.isClosed) break
                        log.error("Error accepting connection: ${e.message}", e)
                    }
                }
            }
        } catch (e: Exception) {
            log.error("Failed to start Nautical Remote Server: ${e.message}", e)
        }
    }

    fun stop() {
        if (!isRunning) return
        try {
            isRunning = false
            serverSocket?.close()
            serverSocket = null
            scope.cancel()
            log.info("Nautical Remote Server stopped")
        } catch (e: Exception) {
            log.error("Error stopping remote server: ${e.message}", e)
        }
    }

    fun getServerUrl(context: Context): String {
        val ip = getLocalIpAddress(context)
        // The token rides in the URL query so the dashboard page and its
        // telemetry fetches pass the gate in handleClient.
        return "http://$ip:$port/?token=$accessToken"
    }

    private fun getLocalIpAddress(context: Context): String {
        return try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wifiManager.connectionInfo.ipAddress
            if (ipInt != 0) {
                InetAddress.getByAddress(
                    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(ipInt).array()
                ).hostAddress ?: "127.0.0.1"
            } else "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine() ?: return
                val parts = line.split(" ")
                val rawPath = if (parts.size > 1) parts[1] else "/"
                val path = rawPath.substringBefore('?')
                val query = rawPath.substringAfter('?', "")
                val token = query.split('&')
                    .map { it.split('=', limit = 2) }
                    .firstOrNull { it.first() == "token" }
                    ?.getOrNull(1)

                val output = s.getOutputStream()
                // EB18-02: token gate for every response (dashboard and
                // telemetry alike); wrong or missing tokens get 401.
                if (token == null || !java.security.MessageDigest.isEqual(
                        accessToken.toByteArray(Charsets.UTF_8),
                        token.toByteArray(Charsets.UTF_8)
                    )
                ) {
                    serveUnauthorized(output)
                    return
                }
                when {
                    path == "/api/telemetry" -> serveTelemetry(output)
                    else -> serveDashboard(output)
                }
            } catch (e: Exception) {
                // Connection closed or interrupted
            }
        }
    }

    private fun serveUnauthorized(output: OutputStream) {
        val body = "401 Unauthorized: open the URL shown by the HUD (it carries the access token)".toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 401 Unauthorized\r\n" +
                "Content-Type: text/plain; charset=UTF-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun serveDashboard(output: OutputStream) {
        val html = getDashboardHtml()
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun serveTelemetry(output: OutputStream) {
        val state = NauticalPlugin.engine?.getCurrentState()
        val sogKn = state?.speedOverGround?.let { it * 1.94384 }
        val cogDeg = state?.courseOverGroundTrue?.let { Math.toDegrees(it) }
        val depthM = state?.depthBelowKeel ?: state?.depthBelowTransducer
        val twaDeg = state?.trueWindAngle?.let { Math.toDegrees(it) }
        val twsKn = state?.windSpeedTrue?.let { it * 1.94384 }
        val swingRadius = app.settings.NAUTICAL_ANCHOR_RADIUS.get()
        val anchorArmed = app.settings.NAUTICAL_ANCHOR_LAT.get() != 0.0
        val anchorStage = if (anchorArmed) {
            NauticalPlugin.getInstance()?.anchorWatchdog?.driftStage?.value?.name?.lowercase() ?: "unknown"
        } else {
            "off"
        }

        fun jf(v: Double?, fmt: String): String = if (v == null) "null" else String.format(Locale.US, fmt, v)
        val json = String.format(
            Locale.US,
            """{"sogKn":%s,"cogDeg":%s,"depthM":%s,"twaDeg":%s,"twsKn":%s,"swingRadiusM":%d,"anchorWatch":"%s"}""",
            jf(sogKn, "%.2f"), jf(cogDeg, "%.1f"), jf(depthM, "%.2f"), jf(twaDeg, "%.1f"), jf(twsKn, "%.2f"),
            swingRadius, anchorStage
        )
        val bytes = json.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=UTF-8\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun getDashboardHtml(): String {
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>OsmAnd Nautical Remote Berth Display</title>
                <style>
                    body {
                        background-color: #0b0f19;
                        color: #f1f5f9;
                        font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
                        margin: 0;
                        padding: 16px;
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                    }
                    .night { background-color: #120000; color: #ff1744; }
                    .night .card { background-color: #200000; border-color: #8b0000; color: #ff1744; }
                    .header { font-size: 20px; font-weight: bold; margin-bottom: 16px; text-transform: uppercase; }
                    .grid {
                        display: grid;
                        grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
                        gap: 16px;
                        width: 100%;
                        max-width: 600px;
                    }
                    .card {
                        background-color: #1e293b;
                        border: 1px solid #334155;
                        border-radius: 12px;
                        padding: 16px;
                        text-align: center;
                    }
                    .label { font-size: 11px; text-transform: uppercase; opacity: 0.7; letter-spacing: 1px; }
                    .value { font-size: 28px; font-weight: bold; margin-top: 4px; }
                    .unit { font-size: 14px; opacity: 0.8; }
                    .badge {
                        display: inline-block;
                        padding: 4px 8px;
                        border-radius: 6px;
                        font-size: 12px;
                        font-weight: bold;
                        margin-top: 8px;
                    }
                    .btn-night {
                        margin-top: 24px;
                        padding: 10px 20px;
                        background-color: #e11d48;
                        color: white;
                        border: none;
                        border-radius: 8px;
                        font-weight: bold;
                        cursor: pointer;
                    }
                </style>
            </head>
            <body>
                <div class="header">OsmAnd Berth Remote</div>
                <div class="grid">
                    <div class="card">
                        <div class="label">Speed (SOG)</div>
                        <div class="value" id="sog">--</div>
                        <div class="unit">knots</div>
                    </div>
                    <div class="card">
                        <div class="label">Course (COG)</div>
                        <div class="value" id="cog">--</div>
                        <div class="unit">degrees</div>
                    </div>
                    <div class="card">
                        <div class="label">Depth Below Keel</div>
                        <div class="value" id="depth">--</div>
                        <div class="unit">meters</div>
                    </div>
                    <div class="card">
                        <div class="label">True Wind Angle</div>
                        <div class="value" id="twa">--</div>
                        <div class="unit">degrees</div>
                    </div>
                    <div class="card">
                        <div class="label">True Wind Speed</div>
                        <div class="value" id="tws">--</div>
                        <div class="unit">knots</div>
                    </div>
                    <div class="card">
                        <div class="label">Anchor Watch</div>
                        <div class="value" id="anchor">--</div>
                        <div class="unit" id="anchor_radius">Radius: -- m</div>
                    </div>
                </div>
                <button class="btn-night" onclick="document.body.classList.toggle('night')">Night Vision Toggle</button>

                <script>
                    async function updateTelemetry() {
                        try {
                            const res = await fetch('/api/telemetry' + location.search);
                            const data = await res.json();
                            const num1 = (v) => v == null ? '--' : v.toFixed(1);
                            const deg = (v) => v == null ? '--' : Math.round(v) + '°';
                            document.getElementById('sog').innerText = num1(data.sogKn);
                            document.getElementById('cog').innerText = deg(data.cogDeg);
                            document.getElementById('depth').innerText = num1(data.depthM);
                            document.getElementById('twa').innerText = deg(data.twaDeg);
                            document.getElementById('tws').innerText = num1(data.twsKn);
                            document.getElementById('anchor_radius').innerText = 'Radius: ' + (data.swingRadiusM == null ? '--' : data.swingRadiusM) + ' m';
                            const anchorEl = document.getElementById('anchor');
                            if (data.anchorWatch === 'critical_drag') anchorEl.innerText = 'CRITICAL DRAG';
                            else if (data.anchorWatch === 'caution') anchorEl.innerText = 'CAUTION';
                            else if (data.anchorWatch === 'safe') anchorEl.innerText = 'HOLDING';
                            else anchorEl.innerText = '--';
                        } catch(e) {}
                    }
                    setInterval(updateTelemetry, 1000);
                    updateTelemetry();
                </script>
            </body>
            </html>
        """.trimIndent()
    }
}
