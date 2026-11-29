package org.blackaddons.blackskija.backend.natives

import org.blackaddons.blackskija.backend.video.Ffmpeg
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/*
 * Provisions FFmpeg for SkijaVideo on first use, never at startup: bytedeco's official build from Maven Central,
 * cached under <gameDir>/blackskija/ffmpeg/<version>/<classifier>/. The version comes from the build-time pin
 * manifest itself, so nothing unpinned is ever downloaded or loaded.
 */
internal object FfmpegNatives {

    private val LOG = LoggerFactory.getLogger("blackskija")

    private val RETRY_AFTER = 30.seconds

    private var loaded: Ffmpeg? = null
    private var failedAt: TimeSource.Monotonic.ValueTimeMark? = null

    // Blocks while downloading, so call it from a video's worker thread. Null if FFmpeg can't be provided.
    @Synchronized
    fun load(): Ffmpeg? {
        loaded?.let { return it }
        // A failure (offline, say) is retried by a later video, but not by every video opened in the meantime.
        if (failedAt?.let { it.elapsedNow() < RETRY_AFTER } == true) return null
        val ffmpeg = runCatching { provision()?.let { Ffmpeg(it) } }
            .onFailure { LOG.error("FFmpeg could not be loaded; SkijaVideo disabled", it) }
            .getOrNull()
        loaded = ffmpeg
        failedAt = if (ffmpeg == null) TimeSource.Monotonic.markNow() else null
        return ffmpeg
    }

    private fun provision(): List<Path>? {
        val integrity = NativeIntegrity.ffmpeg
        val version = integrity.version ?: run {
            LOG.warn("FFmpeg hash manifest missing; SkijaVideo disabled.")
            return null
        }
        val classifier = when (NativePlatform.current) {
            "windows-x64" -> "windows-x86_64"
            "linux-x64" -> "linux-x86_64"
            "macos-x64" -> "macosx-x86_64"
            "macos-arm64" -> "macosx-arm64"
            else -> {
                LOG.warn("No FFmpeg build for {} / {}; SkijaVideo disabled.", System.getProperty("os.name"), System.getProperty("os.arch"))
                return null
            }
        }
        val files = libraries(classifier.substringBefore('-'))
        val dir = NativeCache.ffmpegRoot.resolve(version).resolve(classifier)

        val present = files.all { val f = dir.resolve(it); Files.isRegularFile(f) && Files.size(f) > 0 }
        if (!present || !integrity.verify(dir, classifier, files, version)) {
            Files.createDirectories(dir)
            val url = "${NativeDownloader.MAVEN_CENTRAL}/org/bytedeco/ffmpeg/$version/ffmpeg-$version-$classifier.jar"
            NativeDownloader.fetchJar(url, "org/bytedeco/ffmpeg/$classifier/", files, dir)
            if (!integrity.verify(dir, classifier, files, version)) {
                LOG.error("Downloaded FFmpeg for {} failed SHA-256 verification, refusing to load.", classifier)
                return null
            }
        }
        LOG.info("FFmpeg ready: {} ({})", classifier, version)
        NativeCache.prune(version, NativeCache.ffmpegRoot)
        return files.map(dir::resolve)
    }

    // Dependencies first, so each library finds the ones it links against already loaded by name.
    private fun libraries(os: String): List<String> = when (os) {
        "windows" -> listOf("libwinpthread-1.dll", "avutil-60.dll", "swresample-6.dll", "avcodec-62.dll", "avformat-62.dll", "swscale-9.dll")
        "linux" -> listOf(
            "libdrm.so.2", "libva.so.2", "libva-drm.so.2",
            "libavutil.so.60", "libswresample.so.6", "libavcodec.so.62", "libavformat.so.62", "libswscale.so.9",
        )
        else -> listOf(
            "libatomic.1.dylib", "libavutil.60.dylib", "libswresample.6.dylib", "libavcodec.62.dylib",
            "libavformat.62.dylib", "libswscale.9.dylib",
        )
    }
}
