package dev.dpass

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One local profile, including hidden fields when a feature is switched off. */
internal class NetworkProfile(context:Context,name:String="network") {
    private val prefs=context.getSharedPreferences(name,Context.MODE_PRIVATE)
    private val alias="dev.dpass.hub.$name.v1"
    private fun store()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
    private fun key():SecretKey {
        (store().getKey(alias,null) as? SecretKey)?.let{return it}
        val spec=KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(spec);generateKey()
        }
    }
    fun save(profile:JSONObject){
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        val bytes=profile.toString().toByteArray()
        val encrypted=try{cipher.doFinal(bytes)}finally{bytes.fill(0)}
        check(cipher.iv.size==12)
        prefs.edit().putString("profile",Base64.encodeToString(cipher.iv+encrypted,Base64.NO_WRAP)).apply()
    }
    fun load():JSONObject? {
        val encoded=prefs.getString("profile",null)?:return null
        val blob=Base64.decode(encoded,Base64.NO_WRAP)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,blob,0,12))
        val bytes=cipher.doFinal(blob,12,blob.size-12)
        return try{JSONObject(String(bytes,Charsets.UTF_8))}finally{bytes.fill(0)}
    }
    fun clear(){
        prefs.edit().remove("profile").apply()
        runCatching {store().deleteEntry(alias)}
    }
}
