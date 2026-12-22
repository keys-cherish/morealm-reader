package com.morealm.app.domain.image

import com.morealm.app.domain.entity.BookSource
import com.script.ScriptBindings
import kotlinx.coroutines.CancellationException
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJavaArray
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Thrown when a configured source image decoder did not produce usable bytes. */
class SourceImageDecodeException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Executes Legado-compatible cover/content image decode rules.
 *
 * The decoder is intentionally independent of Coil and BitmapFactory. This keeps the exact
 * `book`, `result`, and `src` bindings testable and lets the synchronous reader cache share the
 * same byte transformation as the Coil fetcher.
 */
object SourceImageDecoder {

    fun decode(
        data: SourceImageData,
        bytes: ByteArray,
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
    ): ByteArray {
        require(bytes.isNotEmpty()) { "source image response is empty: ${data.src}" }
        val source = data.requireSource()
        if (!data.applyDecodeRules) return bytes
        val rule = decodeRule(source, data.isCover)
        if (rule.isNullOrBlank()) return bytes

        val value = try {
            source.evalJS(
                jsStr = rule,
                extraBindings = { bindings: ScriptBindings ->
                    bindings["book"] = data.book
                    bindings["chapter"] = data.chapter
                    bindings["result"] = bytes
                    bindings["src"] = data.src
                },
                coroutineContext = coroutineContext,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw SourceImageDecodeException(
                "image decode script failed for source='${source.bookSourceUrl}' " +
                    "src='${data.src}'",
                failure,
            )
        }

        val decoded = try {
            value.toByteArrayOrNull()
        } catch (failure: Throwable) {
            throw SourceImageDecodeException(
                "image decode script returned an unreadable value for source='${source.bookSourceUrl}' " +
                    "src='${data.src}' (type=${value?.javaClass?.name})",
                failure,
            )
        }
        if (decoded == null || decoded.isEmpty()) {
            throw SourceImageDecodeException(
                "image decode script returned no bytes for source='${source.bookSourceUrl}' " +
                    "src='${data.src}' (type=${value?.javaClass?.name})",
            )
        }
        return decoded
    }

    private fun decodeRule(source: BookSource, isCover: Boolean): String? =
        if (isCover) source.coverDecodeJs else source.ruleContent?.imageDecode

    private fun Any?.toByteArrayOrNull(): ByteArray? {
        return when (this) {
            is ByteArray -> this
            is InputStream -> use { it.readBytes() }
            is ByteBuffer -> duplicate().let { duplicate ->
                ByteArray(duplicate.remaining()).also(duplicate::get)
            }
            is NativeArray -> {
                val result = ByteArray(length.toInt())
                for (index in result.indices) {
                    val item = get(index, this)
                    val number = item as? Number ?: return null
                    result[index] = number.toInt().toByte()
                }
                result
            }
            is NativeJavaArray -> {
                val length = (get("length", this) as? Number)?.toInt() ?: return null
                val result = ByteArray(length)
                for (index in result.indices) {
                    val item = get(index, this)
                    val number = item as? Number ?: return null
                    result[index] = number.toInt().toByte()
                }
                result
            }
            is List<*> -> {
                val result = ByteArray(size)
                for (index in result.indices) {
                    val number = this[index] as? Number ?: return null
                    result[index] = number.toInt().toByte()
                }
                result
            }
            else -> null
        }
    }
}
