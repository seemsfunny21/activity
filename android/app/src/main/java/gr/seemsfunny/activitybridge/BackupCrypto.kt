package gr.seemsfunny.activitybridge

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

object BackupCrypto {
    private fun hex(bytes:ByteArray)=bytes.joinToString(""){ "%02x".format(it.toInt() and 255) }
    fun seal(text:String,password:String):String {
        require(password.length>=12)
        val random=SecureRandom()
        val salt=ByteArray(16).also{random.nextBytes(it)}
        val iv=ByteArray(12).also{random.nextBytes(it)}
        val spec=PBEKeySpec(password.toCharArray(),salt,600000,256)
        val derived=try{SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded}finally{spec.clearPassword()}
        try{
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(derived,"AES"),GCMParameterSpec(128,iv))
            cipher.updateAAD("activity-vault-v1".toByteArray(Charsets.UTF_8))
            return JSONObject().put("format","activity-vault-v1").put("salt",hex(salt)).put("iv",hex(iv)).put("ciphertext",hex(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))).toString()
        }finally{derived.fill(0)}
    }
}
