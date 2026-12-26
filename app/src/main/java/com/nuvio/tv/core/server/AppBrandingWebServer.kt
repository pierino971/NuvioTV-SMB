package com.nuvio.tv.core.server

import com.nuvio.tv.core.branding.AppBrandingRepository
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream

class AppBrandingWebServer(
    private val onLogoUploaded: (bytes: ByteArray) -> Result<Unit>,
    private val onNameUpdated: (name: String) -> Unit,
    port: Int
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response = when {
        session.method == Method.GET && session.uri == "/" ->
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", htmlPage())

        session.method == Method.POST && session.uri == "/api/name" -> handleName(session)

        session.method == Method.POST && session.uri == "/api/logo" -> handleLogo(session)

        else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
    }

    private fun handleName(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (length <= 0L || length > 1024L) {
            return jsonResponse(Response.Status.BAD_REQUEST, """{"error":"Invalid app name"}""")
        }
        val bytes = readExact(session, length.toInt())
        val name = bytes.decodeToString().trim()
        onNameUpdated(name)
        return jsonResponse(Response.Status.OK, """{"ok":true}""")
    }

    private fun handleLogo(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull()
        if (length == null || length <= 0L || length > MAX_LOGO_BYTES) {
            return jsonResponse(Response.Status.BAD_REQUEST, """{"error":"Invalid or oversized image"}""")
        }
        val bytes = readExact(session, length.toInt())
        val result = onLogoUploaded(bytes)
        return result.fold(
            onSuccess = { jsonResponse(Response.Status.OK, """{"ok":true}""") },
            onFailure = { err ->
                val msg = (err.message ?: "Invalid image")
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "")
                jsonResponse(Response.Status.BAD_REQUEST, """{"error":"$msg"}""")
            }
        )
    }

    private fun readExact(session: IHTTPSession, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length.coerceAtMost(256 * 1024))
        val buf = ByteArray(16 * 1024)
        var remaining = length
        while (remaining > 0) {
            val read = session.inputStream.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun htmlPage(): String {
        val appName = AppBrandingRepository.effectiveAppName()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$appName Branding</title>
            <style>
              body{font-family:system-ui,-apple-system,sans-serif;background:#0f1115;color:#f3f4f6;max-width:520px;margin:24px auto;padding:16px}
              .card{background:#181b22;border:1px solid #2b303c;border-radius:12px;padding:16px;margin-top:16px}
              input[type=text],input[type=file]{width:100%;padding:10px;border-radius:8px;border:1px solid #374151;background:#0f1115;color:#fff;margin-top:8px;box-sizing:border-box}
              button{background:#e5e7eb;color:#111827;border:0;border-radius:8px;padding:10px 14px;font-weight:600;cursor:pointer;margin-top:10px}
              #status{margin-top:12px;color:#93c5fd;font-size:.9rem}
            </style></head><body>
            <h1>App Branding</h1>
            <div class="card">
              <strong>Custom App Name</strong>
              <input id="name" type="text" maxlength="48" value="$appName">
              <button onclick="saveName()">Save Name</button>
            </div>
            <div class="card">
              <strong>Custom Starting Logo</strong>
              <input id="file" type="file" accept="image/*">
              <button onclick="uploadLogo()">Upload Logo</button>
            </div>
            <div id="status"></div>
            <script>
              const s=document.getElementById('status');
              async function saveName(){
                const v=document.getElementById('name').value;
                const r=await fetch('/api/name',{method:'POST',headers:{'Content-Type':'text/plain'},body:v});
                s.textContent=r.ok?'App name saved!':'Failed to save name.';
              }
              async function uploadLogo(){
                const f=document.getElementById('file').files[0];
                if(!f){s.textContent='Select an image file first.';return;}
                s.textContent='Uploading logo...';
                const r=await fetch('/api/logo',{method:'POST',body:f});
                const d=await r.json();
                s.textContent=r.ok?'Logo updated!':('Error: '+(d.error||'Failed'));
              }
            </script></body></html>
        """.trimIndent()
    }

    private fun jsonResponse(status: Response.Status, body: String): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", body)

    companion object {
        const val MAX_LOGO_BYTES = 10L * 1024L * 1024L

        fun startOnAvailablePort(
            onLogoUploaded: (bytes: ByteArray) -> Result<Unit>,
            onNameUpdated: (name: String) -> Unit,
            startPort: Int = 8098,
            maxAttempts: Int = 10
        ): AppBrandingWebServer? {
            for (port in startPort until startPort + maxAttempts) {
                val server = AppBrandingWebServer(onLogoUploaded, onNameUpdated, port)
                if (runCatching { server.start(SOCKET_READ_TIMEOUT, false) }.isSuccess) return server
            }
            return null
        }
    }
}
