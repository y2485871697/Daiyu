package app.daiyu.android.model.generation

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.catalog.*
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.net.HttpURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Standalone on-device check. Use only offline output metadata. No network or app storage. */
object MediaOutputDeviceCheck {
    private val base = ModelSettings("https://example.invalid/v1", "plain", "fixture", false)
    private fun target(s: ModelSettings, image: Boolean = false) = MediaTarget.from("slot", s, image)

    @JvmStatic fun main(args: Array<String>) {
        catalog()
        println("MEDIA_OUTPUT_OK")
    }

    private fun catalog() {
        val data = """{"data":[{"id":"novel-a","architecture":{"output_modalities":["video"]}},
            {"id":"novel-b","outputModalities":["image"]},
            {"id":"viewer","name":"HappyWan","input_modalities":["video","image"]},
            {"id":"viewer-t2v","output_modalities":["text"]},
            {"id":"mixed-t2v","output_modalities":["text","video"]},
            {"id":"clash-t2v","output_modalities":["video"],"architecture":{"outputModalities":["image"]}},
            {"id":"bad-t2v","output_modalities":"video"}]}"""
        val records = RemoteModelFetcher { url -> object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getInputStream() = data.byteInputStream()
        } }.fetch(base.endpoint, "", RemoteModelProtocol.OPENAI)
        check(records.map { it.output } == listOf(CatalogOutput.VIDEO, CatalogOutput.IMAGE, null) + List(4) { CatalogOutput.OTHER })
        for (record in records) {
            val p = CatalogModelParameters.newModel(record).settings
            val saved = CatalogModelParametersCodec.decode(CatalogModelParametersCodec.encode(p))
            check(saved == p)
            val s = saved.applyTo(base, record.id)
            val frozen = ProviderSnapshot.capture(s).asModelSettings()
            check(frozen.catalogOutput == record.output)
            for (ref in listOf(false, true)) {
                val t = target(frozen, ref)
                when (record.output) {
                    CatalogOutput.VIDEO -> check(t?.video == true)
                    CatalogOutput.IMAGE -> check(t?.video == false)
                    else -> check(t == null)
                }
                if (t != null) check(runCatching { MediaCapabilityLookup.textSnapshot(frozen, ReasoningEffort.DEFAULT, true) }
                    .exceptionOrNull() is MediaLookupFailure)
            }
        }
        fun custom(body: String) = target(base.copy(catalogOutput = CatalogOutput.VIDEO,
            requestOptions = ProviderRequestOptions(customBody = body)))
        check(custom("""{"model":"another"}""") == null)
        check(custom("""{"daiyu_image_config":{}}""")?.video == false)
        check(target(base.copy(model = "happywan-chat")) == null)
        check(target(base.copy(model = "runway/viewer")) == null)
    }
}
