package org.mochiapps.glasses.companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.*
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val GEMINI_NATIVE_VIDEO_MODEL = "gemini-4-live"

internal enum class ReplyLanguage(val label:String,val tag:String,val instruction:String) {
    English("English","en","Answer and speak in English."),
    Mandarin("中文（普通话）","zh","Write in Simplified Chinese and speak Mandarin.");
    val rule get() = "Primary Language: $label. $instruction This applies to narration, captions, image descriptions, questions and titles regardless of the language of the input, profile, scene or earlier turns. Preserve names, quoted text and the wearer's notes in their original wording."
}

internal class ModelServices(context: Context) {
    private val prefs = context.getSharedPreferences("model_services",Context.MODE_PRIVATE)
    private val alias = "org.mochiapps.glasses.credentials.v1"
    var primaryLanguage by mutableStateOf(ReplyLanguage.entries.firstOrNull {it.tag==prefs.getString("primary_language","en")} ?: ReplyLanguage.English)
        private set
    fun chooseLanguage(value:ReplyLanguage) {
        primaryLanguage=value
        prefs.edit().putString("primary_language",value.tag).apply()
    }
    var revision by mutableIntStateOf(0); private set
    val openModel get() = prefs.getString("open_model", "gpt-5.4-mini")!!

    private fun encryptionKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun configured(slot: String) = prefs.contains(slot)
    /** What the wearer sees and hears when a key is missing: which key, and where to add it. */
    fun missing(slot: String) = when (slot) {
        "openai" -> "Add your OpenAI key on the phone first: Settings, Model services, OpenAI. Or try sample answers from the home screen."
        "gemini" -> "The Visual assistant needs a Gemini key. Add it on the phone: Settings, Model services, Gemini Live."
        else -> "Add the key for this service on the phone first: Settings, Model services."
    }
    fun secret(slot: String): String {
        val raw = prefs.getString(slot,null) ?: error(missing(slot))
        return try {
            val (iv,data) = raw.split('.',limit=2)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,encryptionKey(),GCMParameterSpec(128,Base64.decode(iv,Base64.NO_WRAP)))
            cipher.updateAAD(slot.toByteArray())
            String(cipher.doFinal(Base64.decode(data,Base64.NO_WRAP)),Charsets.UTF_8)
        } catch (_: Exception) { error("Replace this credential in Settings.") }
    }
    fun verified(slot: String) = configured(slot) && prefs.getBoolean(slot+"_verified",false)

    private fun validKey(value: String): String = value.trim().also { key ->
        require(key.isNotEmpty() && key.length<=8192 && key.all { it.code in 33..126 }) { "Check the credential and try again." }
    }

    private fun encrypt(slot: String, key: String): String {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,encryptionKey())
        cipher.updateAAD(slot.toByteArray())
        return Base64.encodeToString(cipher.iv,Base64.NO_WRAP)+"."+
            Base64.encodeToString(cipher.doFinal(key.toByteArray()),Base64.NO_WRAP)
    }

    suspend fun verify(slot: String, draft: String,
                       authenticate: suspend (String,String)->Unit = ::verifyProviderKey) {
        require(slot in setOf("openai","gemini"))
        val previous=prefs.getString(slot,null)
        val key=if(draft.isBlank()) secret(slot) else validKey(draft)
        authenticate(slot,key)
        // An older response must never undo removal or replace a newer verified key.
        check(previous==prefs.getString(slot,null)) { "The credential changed. Verify again." }
        val editor=prefs.edit()
        if (draft.isNotBlank()) editor.putString(slot,encrypt(slot,key))
        editor.putBoolean(slot+"_verified",true).apply()
        revision++
    }

    private fun validId(selection: String): String = selection.trim().also {
        require(it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "Enter a valid model ID." }
    }
    /** The OpenAI model. The Visual assistant's Gemini model is fixed. */
    fun saveModel(selection: String) {
        prefs.edit().putString("open_model",validId(selection)).apply()
        revision++
    }
    fun forget(slot: String) {
        prefs.edit().remove(slot).remove(slot+"_verified").apply()
        revision++
    }
}

private suspend fun verifyProviderKey(slot:String, key:String) {
    val request=okhttp3.Request.Builder()
    val endpoint=when(slot) {
        "openai" -> request.url("https://api.openai.com/v1/models").header("Authorization","Bearer "+key)
        "gemini" -> request.url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1").header("x-goog-api-key",key)
        else -> error("Unknown provider")
    }
    val data=try {
        kotlinx.coroutines.withTimeoutOrNull(15000) { EventServices.bytes(endpoint.build(),2L*1024*1024) }
            ?: error("Verification timed out. Try again.")
    } catch(e:ServiceHttpError) {
        error(when(e.status) {
            400,401 -> "The provider rejected this key."
            403 -> "Access denied. Check this key’s API restrictions and model-list permission."
            429 -> "Rate or quota limit reached. Try again later."
            else -> "Verification failed (HTTP ${e.status})."
        })
    }
    val response=org.json.JSONObject(String(data,Charsets.UTF_8))
    val list=response.optJSONArray(if(slot=="openai") "data" else "models")
    check(list!=null) { "The provider did not return a model list." }
}
