package br.com.unifique.checklists

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tranca e abre a chave de dados do técnico com uma senha: PBKDF2-SHA256 + AES-256-GCM.
 * Só bibliotecas padrão do Java, sem nada do Android, para dar para testar fora do celular.
 * O formato tem de bater com app_acessos.py do repositório gestao-infra.
 */
object Cofre {
    const val ITERACOES = 600_000

    /** Chave trancada. Os campos binários ficam em base64, como no acessos.json. */
    data class Trancada(val iteracoes: Int, val sal: String, val iv: String, val chave: String)

    fun contexto(tipo: String, login: String, emissao: String) = "checklists-infra|$tipo|$login|$emissao"

    fun trancar(senha: String, chaveDados: ByteArray, contexto: String): Trancada {
        val sorteio = SecureRandom()
        val sal = ByteArray(16).also(sorteio::nextBytes)
        val iv = ByteArray(12).also(sorteio::nextBytes)
        val cifra = cifra(Cipher.ENCRYPT_MODE, senha, sal, ITERACOES, iv, contexto)
        val b64 = Base64.getEncoder()
        return Trancada(ITERACOES, b64.encodeToString(sal), b64.encodeToString(iv), b64.encodeToString(cifra.doFinal(chaveDados)))
    }

    /** Devolve a chave de dados, ou null se a senha estiver errada ou o registro estiver adulterado. */
    fun abrir(senha: String, t: Trancada, contexto: String): ByteArray? {
        if (senha.isEmpty()) return null
        return try {
            val b64 = Base64.getDecoder()
            cifra(Cipher.DECRYPT_MODE, senha, b64.decode(t.sal), t.iteracoes, b64.decode(t.iv), contexto)
                .doFinal(b64.decode(t.chave))
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Dados do técnico publicados pelo Gestão Infra (AES-256-GCM + gzip). null = chave errada ou arquivo adulterado. */
    fun abrirDados(chaveDados: ByteArray, iv: String, dados: String, contexto: String): String? = try {
        val b64 = Base64.getDecoder()
        val puro = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(chaveDados, "AES"), GCMParameterSpec(128, b64.decode(iv)))
            updateAAD(contexto.toByteArray(Charsets.UTF_8))
            doFinal(b64.decode(dados))
        }
        GZIPInputStream(puro.inputStream()).use { String(it.readBytes(), Charsets.UTF_8) }
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: IOException) {
        null
    }

    /** iv (12 bytes) + AES-256-GCM: o que passa entre o gestor e o PC (app_gestor.py). O contexto prende ao acesso e ao nome do anexo. */
    fun lacrar(chave: ByteArray, puro: ByteArray, contexto: String): ByteArray {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        return iv + Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(chave, "AES"), GCMParameterSpec(128, iv))
            updateAAD(contexto.toByteArray(Charsets.UTF_8))
            doFinal(puro)
        }
    }

    /** null = de outro acesso, de outro anexo ou adulterado. */
    fun deslacrar(chave: ByteArray, lacrado: ByteArray, contexto: String): ByteArray? = try {
        if (lacrado.size < 28) null else Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(chave, "AES"), GCMParameterSpec(128, lacrado, 0, 12))
            updateAAD(contexto.toByteArray(Charsets.UTF_8))
            doFinal(lacrado, 12, lacrado.size - 12)
        }
    } catch (e: GeneralSecurityException) {
        null
    }

    private fun cifra(modo: Int, senha: String, sal: ByteArray, iteracoes: Int, iv: ByteArray, contexto: String): Cipher {
        val spec = PBEKeySpec(senha.toCharArray(), sal, iteracoes, 256)
        val derivada = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(modo, SecretKeySpec(derivada, "AES"), GCMParameterSpec(128, iv))
            updateAAD(contexto.toByteArray(Charsets.UTF_8))
        }
    }
}
