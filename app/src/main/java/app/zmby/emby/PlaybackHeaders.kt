package app.zmby.emby

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Wire-only playback credentials. Local JSON writers must never serialize their values. */
@Serializable(with = PlaybackHeaders.Serializer::class)
class PlaybackHeaders(private val payload: JsonElement) {
    fun values(): Map<String, String> {
        val obj = payload as? JsonObject ?: throw EmbyException("片源请求头格式无效")
        return obj.mapValues { (_, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw EmbyException("片源请求头值无效")
        }
    }

    override fun toString() = "[媒体请求头]"

    object Serializer : KSerializer<PlaybackHeaders> {
        private val wire = JsonElement.serializer()
        override val descriptor = wire.descriptor
        override fun deserialize(decoder: Decoder) = PlaybackHeaders(wire.deserialize(decoder))
        override fun serialize(encoder: Encoder, value: PlaybackHeaders) = wire.serialize(encoder, JsonNull)
    }
}
