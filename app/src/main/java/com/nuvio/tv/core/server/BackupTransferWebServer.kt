package com.nuvio.tv.core.server

import com.nuvio.tv.core.branding.AppBrandingRepository
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class BackupTransferWebServer(
    private val exportJsonProvider: (includeCredentials: Boolean) -> Pair<String, String>,
    private val onImportJson: (jsonText: String, replace: Boolean) -> Result<String>,
    port: Int
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response = when {
        session.method == Method.GET && session.uri == "/" ->
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", htmlPage())

        session.method == Method.GET && session.uri == "/api/backup" -> {
            val includeCreds = session.parameters["credentials"]?.firstOrNull()?.equals("true", ignoreCase = true) == true
            val (fileName, json) = runCatching { exportJsonProvider(includeCreds) }.getOrElse { err ->
                return jsonResponse(Response.Status.INTERNAL_ERROR, """{"error":"${escapeJson(err.message ?: "export_failed")}"}""")
            }
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            newFixedLengthResponse(
                Response.Status.OK,
                "application/json; charset=utf-8",
                ByteArrayInputStream(bytes),
                bytes.size.toLong()
            ).apply {
                addHeader("Content-Disposition", "attachment; filename=\"$fileName\"")
                addHeader("Cache-Control", "no-store")
            }
        }

        session.method == Method.POST && session.uri == "/api/backup" -> handleImport(session)

        else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
    }

    private fun handleImport(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull()
        if (length == null || length <= 0L || length > MAX_BACKUP_BYTES) {
            return jsonResponse(Response.Status.BAD_REQUEST, """{"error":"Invalid or oversized backup file"}""")
        }
        val replace = session.parameters["mode"]?.firstOrNull()?.equals("replace", ignoreCase = true) == true
        val out = ByteArrayOutputStream(length.toInt().coerceAtMost(256 * 1024))
        val buf = ByteArray(16 * 1024)
        var remaining = length.toInt()
        while (remaining > 0) {
            val read = session.inputStream.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        val body = out.toString(StandardCharsets.UTF_8.name())
        val result = onImportJson(body, replace)
        return result.fold(
            onSuccess = { summary ->
                jsonResponse(Response.Status.OK, """{"ok":true,"summary":"${escapeJson(summary)}"}""")
            },
            onFailure = { err ->
                jsonResponse(Response.Status.BAD_REQUEST, """{"error":"${escapeJson(err.message ?: "Invalid backup JSON")}"}""")
            }
        )
    }

    private fun htmlPage(): String {
        val appName = escapeHtml(AppBrandingRepository.effectiveAppName())
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$appName Backup &amp; Restore</title>
            <style>
              body{font-family:system-ui,-apple-system,sans-serif;background:#0f1115;color:#f3f4f6;max-width:520px;margin:24px auto;padding:16px}
              h1{font-size:1.3rem;margin-bottom:4px}p{color:#9ca3af;font-size:.92rem}
              .card{background:#181b22;border:1px solid #2b303c;border-radius:12px;padding:16px;margin-top:16px}
              button,a.btn{display:inline-block;background:#e5e7eb;color:#111827;border:0;border-radius:8px;padding:10px 14px;font-weight:600;text-decoration:none;cursor:pointer;margin-top:8px;margin-right:8px}
              a.btn.sec{background:#2b303c;color:#f3f4f6}
              label{display:block;margin-top:10px;font-size:.9rem}
              input[type=file]{width:100%;margin-top:8px;color:#d1d5db}
              #status{margin-top:12px;font-size:.9rem;color:#93c5fd}
            </style></head><body>
            <h1>$appName Backup &amp; Restore</h1>
            <p>Download or upload a v1 JSON backup compatible with NuvioTV, NuvioMobile, and NuvioDesktop.</p>
            <div class="card">
              <strong>Export Backup</strong><br>
              <a class="btn" href="/api/backup?credentials=false">Download JSON</a>
              <a class="btn sec" href="/api/backup?credentials=true">Include Credentials</a>
            </div>
            <div class="card">
              <strong>Import Backup</strong>
              <input id="file" type="file" accept=".json,application/json">
              <label><input id="replace" type="checkbox"> Replace existing data (unchecked = Merge)</label>
              <button onclick="upload()">Upload &amp; Restore</button>
              <div id="status"></div>
            </div>
            <script>
              async function upload(){
                const f=document.getElementById('file').files[0];
                const s=document.getElementById('status');
                if(!f){s.textContent='Choose a .json backup file first.';return;}
                const mode=document.getElementById('replace').checked?'replace':'merge';
                s.textContent='Uploading...';
                try{
                  const txt=await f.text();
                  const r=await fetch('/api/backup?mode='+mode,{method:'POST',headers:{'Content-Type':'application/json'},body:txt});
                  const d=await r.json();
                  s.textContent=r.ok?('Done: '+(d.summary||'Imported')):('Error: '+(d.error||'Failed'));
                }catch(e){s.textContent='Error: '+e.message;}
              }
            </script></body></html>
        """.trimIndent()
    }

    private fun jsonResponse(status: Response.Status, body: String): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", body)

    private fun escapeJson(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "")

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    companion object {
        const val MAX_BACKUP_BYTES = 16L * 1024L * 1024L

        fun startOnAvailablePort(
            exportJsonProvider: (includeCredentials: Boolean) -> Pair<String, String>,
            onImportJson: (jsonText: String, replace: Boolean) -> Result<String>,
            startPort: Int = 8096,
            maxAttempts: Int = 10
        ): BackupTransferWebServer? {
            for (port in startPort until startPort + maxAttempts) {
                val server = BackupTransferWebServer(exportJsonProvider, onImportJson, port)
                if (runCatching { server.start(SOCKET_READ_TIMEOUT, false) }.isSuccess) return server
            }
            return null
        }
    }
}
