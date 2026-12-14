package com.rajababu.neha

import android.content.Context
import org.vosk.Model
import java.io.File
import java.io.FileOutputStream

/**
 * One shared copy of the bundled Vosk Hindi model. It is used by the wake-word service ("नेहा")
 * and by MainActivity to understand commands offline, so no Google language pack is needed.
 */
object VoskModelHolder {
    private const val MODEL_DIR = "model-hi"
    private var model: Model? = null

    @Synchronized
    fun get(ctx: Context): Model {
        model?.let { return it }
        val app = ctx.applicationContext
        val dir = prepare(app)
        return Model(dir.absolutePath).also { model = it }
    }

    /** Copies the model out of the APK once; Vosk needs a real directory. */
    private fun prepare(ctx: Context): File {
        val dest = File(ctx.filesDir, MODEL_DIR)
        val marker = File(dest, ".copied_v1")
        if (marker.exists()) return dest
        if (ctx.assets.list(MODEL_DIR).isNullOrEmpty()) throw IllegalStateException("model-hi missing from assets")
        dest.deleteRecursively()
        copyAssetDir(ctx, MODEL_DIR, dest)
        marker.writeText("ok")
        return dest
    }

    private fun copyAssetDir(ctx: Context, assetPath: String, target: File) {
        val children = ctx.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            ctx.assets.open(assetPath).use { input -> FileOutputStream(target).use { input.copyTo(it) } }
        } else {
            target.mkdirs()
            for (c in children) copyAssetDir(ctx, "$assetPath/$c", File(target, c))
        }
    }
}
