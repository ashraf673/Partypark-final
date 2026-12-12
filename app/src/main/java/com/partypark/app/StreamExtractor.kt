package com.partypark.app

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Resolves a pasted link to a real media file, the same way a watch-party app
 * does: let the site build the stream URL, then play that file ourselves.
 */
class StreamExtractor(private val host: FrameLayout) {

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var generation = 0

    fun cancel() {
        generation++
        destroyWeb()
    }

    fun extractYoutube(
        videoId: String,
        quality: String,
        onResult: (videoUrl: String?, audioUrl: String?) -> Unit
    ) {
        val gen = ++generation
        destroyWeb()
        val progressive = HashMap<Int, String>()
        val videos = HashMap<Int, String>()
        val audios = HashMap<Int, String>()
        val done = AtomicBoolean(false)

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            if (gen != generation) return
            val pair = pickStreams(quality, progressive, videos, audios)
            destroyWeb()
            onResult(pair.first, pair.second)
        }

        val view = makeWeb(blockVideoPlayback = false) { url ->
            if (gen != generation || !url.contains("videoplayback")) return@makeWeb
            val clean = stripPlaybackParams(url)
            val itag = itagOf(clean)
            val mime = mimeOf(clean)
            if (itag in PROGRESSIVE) {
                progressive[itag] = clean
                if (quality != "144" && (quality != "high" || itag == 22)) main.post { finish() }
            } else if (mime.startsWith("video/") && itag > 0) {
                videos[itag] = clean
            } else if (mime.startsWith("audio/") && itag > 0) {
                audios[itag] = clean
            }
            val ready144 = quality == "144" && videos.containsKey(160) && audios.isNotEmpty()
            val readyHigh = quality == "high" && (videos.containsKey(137) || videos.containsKey(136)) && audios.isNotEmpty()
            val readyAuto = quality == "auto" && videos.isNotEmpty() && audios.isNotEmpty()
            if (ready144 || readyHigh || readyAuto) main.postDelayed({ finish() }, 900)
        }
        val vq = when (quality) {
            "144" -> "tiny"
            "high" -> "hd1080"
            else -> "auto"
        }
        view.loadUrl("https://www.youtube.com/embed/$videoId?autoplay=1&mute=1&playsinline=1&vq=$vq")
        main.postDelayed({
            if (gen != generation || progressive.isNotEmpty() || videos.isNotEmpty()) return@postDelayed
            web?.loadUrl("https://m.youtube.com/watch?v=$videoId&mute=1")
        }, 4000)
        main.postDelayed({ if (gen == generation) finish() }, 10000)
    }

    fun extractDrive(fileId: String, onResult: (String?) -> Unit) {
        val gen = ++generation
        destroyWeb()
        val done = AtomicBoolean(false)
        fun finish(url: String?) {
            if (!done.compareAndSet(false, true)) return
            if (gen != generation) return
            destroyWeb()
            onResult(url)
        }
        val view = makeWeb(blockVideoPlayback = false) { url ->
            if (gen != generation || !isDriveStream(url)) return@makeWeb
            main.post { finish(url) }
        }
        val probe = object : Runnable {
            var tries = 0
            override fun run() {
                if (gen != generation || done.get() || web == null) return
                view.evaluateJavascript(DRIVE_PROBE) { raw ->
                    val value = unquote(raw)
                    if (value.startsWith("http")) finish(value)
                }
                tries++
                if (tries < 12 && gen == generation && !done.get()) main.postDelayed(this, 700)
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (isDriveStream(url)) {
                    main.post { finish(url) }
                    return WebResourceResponse("video/mp4", null, ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(
                    "(function(){var nodes=document.querySelectorAll('video,audio');for(var i=0;i<nodes.length;i++){nodes[i].muted=true;nodes[i].volume=0;nodes[i].pause();}})()",
                    null
                )
                main.post(probe)
            }
        }
        view.loadUrl("https://drive.google.com/file/d/$fileId/view")
        main.postDelayed({ if (gen == generation) finish(null) }, 9000)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWeb(blockVideoPlayback: Boolean, onUrl: (String) -> Unit): WebView {
        destroyWeb()
        val view = WebView(host.context)
        val settings = view.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.userAgentString = UA
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(
                    "(function(){var nodes=document.querySelectorAll('video,audio');for(var i=0;i<nodes.length;i++){nodes[i].muted=true;nodes[i].volume=0;if(nodes[i].play)nodes[i].play();}})()",
                    null
                )
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (url.contains("videoplayback") || url.contains("googlevideo.com")) onUrl(url)
                if (blockVideoPlayback && (url.contains("videoplayback") || url.contains("mime=audio") || url.contains("mime=video"))) {
                    return WebResourceResponse("video/mp4", null, ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
        view.alpha = 0f
        view.layoutParams = FrameLayout.LayoutParams(1, 1)
        host.addView(view)
        web = view
        return view
    }

    private fun destroyWeb() {
        val view = web ?: return
        web = null
        try {
            view.onPause()
            view.resumeTimers()
            view.loadUrl("about:blank")
            view.stopLoading()
        } catch (_: Exception) {
        }
        host.removeView(view)
        view.destroy()
    }

    private fun pickStreams(
        quality: String,
        progressive: Map<Int, String>,
        videos: Map<Int, String>,
        audios: Map<Int, String>
    ): Pair<String?, String?> {
        fun withAudio(order: List<Int>, audioOrder: List<Int>): Pair<String?, String?>? {
            val video = best(videos, order) ?: return null
            val audio = best(audios, audioOrder) ?: return null
            return video to audio
        }
        return when (quality) {
            "144" -> withAudio(listOf(160, 133, 134), listOf(139, 249, 140, 250))
                ?: single(progressive[18] ?: progressive.values.firstOrNull())
                ?: (null to null)
            "high" -> single(progressive[22])
                ?: withAudio(listOf(137, 136, 135), listOf(140, 141, 251))
                ?: single(progressive.values.firstOrNull())
                ?: (null to null)
            else -> {
                val prog = listOf(18, 22, 37).firstNotNullOfOrNull { progressive[it] }
                single(prog) ?: withAudio(VIDEO_ORDER, AUDIO_ORDER) ?: (null to null)
            }
        }
    }

    private fun single(url: String?): Pair<String?, String?>? {
        if (url == null) return null
        return url to null
    }

    private fun best(map: Map<Int, String>, order: List<Int>): String? {
        for (itag in order) {
            map[itag]?.let { return it }
        }
        return map.values.firstOrNull()
    }

    private fun itagOf(url: String): Int {
        return Regex("[?&]itag=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    private fun mimeOf(url: String): String {
        val raw = Regex("[?&]mime=([^&]+)").find(url)?.groupValues?.get(1) ?: return ""
        return URLDecoder.decode(raw, "UTF-8")
    }

    private fun stripPlaybackParams(url: String): String {
        val uri = Uri.parse(url)
        val builder = uri.buildUpon().clearQuery()
        for (name in uri.queryParameterNames) {
            if (name == "range" || name == "rn" || name == "rbuf") continue
            for (value in uri.getQueryParameters(name)) builder.appendQueryParameter(name, value)
        }
        return builder.build().toString()
    }

    private fun isDriveStream(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.contains("googleusercontent.com")) return false
        return lower.contains("=dv") || lower.contains("mime=video") || lower.contains("videoplayback")
    }

    private fun unquote(raw: String?): String {
        if (raw == null) return ""
        return raw.trim().trim('"')
            .replace("\\/", "/")
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
    }

    companion object {
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private val PROGRESSIVE = setOf(18, 22, 37)
        private val VIDEO_ORDER = listOf(137, 136, 135, 134, 133)
        private val AUDIO_ORDER = listOf(140, 141, 139)
        private val DRIVE_PROBE =
            "(function(){var m=document.querySelector('meta[property=\"og:video\"]')||document.querySelector('meta[property=\"og:video:url\"]');" +
                "if(m&&m.content&&m.content.indexOf('http')===0)return m.content;" +
                "var v=document.querySelector('video');var s=v?(v.currentSrc||v.src||''):'';" +
                "if(s.indexOf('http')===0)return s;return '';})()"
    }
}
