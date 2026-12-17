package com.synapse.wa.crypto

import com.google.common.truth.Truth.assertThat
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.signers.MLDSASigner
import org.junit.Test
import java.security.SecureRandom

class NistAcvpKatTest {
    @Test
    fun `ml kem 768 matches official NIST ACVP keygen encap and decap vectors`() {
        verifyMlKemVectors(
            resourcePath = "acvp/ml_kem_768_acvp.json",
            params = MLKEMParameters.ml_kem_768,
            expectedEkSize = 1184,
            expectedDkSize = 2400,
            expectedCtSize = 1088,
        )
    }

    @Test
    fun `ml kem 1024 matches official NIST ACVP keygen encap and decap vectors`() {
        verifyMlKemVectors(
            resourcePath = "acvp/ml_kem_1024_acvp.json",
            params = MLKEMParameters.ml_kem_1024,
            expectedEkSize = 1568,
            expectedDkSize = 3168,
            expectedCtSize = 1568,
        )
    }

    @Test
    fun `ml dsa 65 matches official NIST ACVP keygen siggen and sigver vectors`() {
        val root = loadAcvpJson("acvp/ml_dsa_65_acvp.json")
        val params = MLDSAParameters.ml_dsa_65

        val keyGenCases = root.array("keyGen")
        assertThat(keyGenCases).isNotEmpty()
        for (tc in keyGenCases) {
            val seed = tc.hex("seed")
            val expectedPk = tc.hex("pk")
            val expectedSk = tc.hex("sk")
            assertThat(expectedPk.size).isEqualTo(1952)
            assertThat(expectedSk.size).isEqualTo(4032)

            val gen = MLDSAKeyPairGenerator()
            gen.init(MLDSAKeyGenerationParameters(SingleShotRandom(seed), params))
            val pair = gen.generateKeyPair()
            val pub = pair.public as MLDSAPublicKeyParameters
            val priv = pair.private as MLDSAPrivateKeyParameters
            assertThat(pub.encoded).isEqualTo(expectedPk)
            assertThat(priv.privateKey).isEqualTo(expectedSk)
        }

        val detCases = root.array("sigGenDeterministic")
        assertThat(detCases).isNotEmpty()
        for (tc in detCases) {
            val sk = tc.hex("sk")
            val message = tc.hex("message")
            val context = tc.hex("context")
            val expectedSig = tc.hex("signature")
            assertThat(expectedSig.size).isEqualTo(3309)

            val priv = MLDSAPrivateKeyParameters(params, sk)
            val signer = MLDSASigner()
            signer.init(true, ParametersWithContext(priv, context))
            signer.update(message, 0, message.size)
            val sig = signer.generateSignature()
            assertThat(sig).isEqualTo(expectedSig)
        }

        val hedgedCases = root.array("sigGenHedged")
        assertThat(hedgedCases).isNotEmpty()
        for (tc in hedgedCases) {
            val sk = tc.hex("sk")
            val message = tc.hex("message")
            val context = tc.hex("context")
            val rnd = tc.hex("rnd")
            val expectedSig = tc.hex("signature")

            val priv = MLDSAPrivateKeyParameters(params, sk)
            val signer = MLDSASigner()
            val withRand = ParametersWithRandom(priv, SingleShotRandom(rnd))
            signer.init(true, ParametersWithContext(withRand, context))
            signer.update(message, 0, message.size)
            val sig = signer.generateSignature()
            assertThat(sig).isEqualTo(expectedSig)
        }

        val verCases = root.array("sigVer")
        assertThat(verCases.size).isAtLeast(4)
        var verifiedPassCount = 0
        var verifiedFailCount = 0
        for (tc in verCases) {
            val pk = tc.hex("pk")
            val message = tc.hex("message")
            val context = tc.hex("context")
            val signature = tc.hex("signature")
            val expectedPassed = tc.bool("testPassed")

            val pub = MLDSAPublicKeyParameters(params, pk)
            val verifier = MLDSASigner()
            verifier.init(false, ParametersWithContext(pub, context))
            verifier.update(message, 0, message.size)
            val actual = verifier.verifySignature(signature)
            assertThat(actual).isEqualTo(expectedPassed)
            if (expectedPassed) verifiedPassCount++ else verifiedFailCount++
        }
        assertThat(verifiedPassCount).isAtLeast(1)
        assertThat(verifiedFailCount).isAtLeast(1)
    }

    private fun verifyMlKemVectors(
        resourcePath: String,
        params: MLKEMParameters,
        expectedEkSize: Int,
        expectedDkSize: Int,
        expectedCtSize: Int,
    ) {
        val root = loadAcvpJson(resourcePath)

        val keyGenCases = root.array("keyGen")
        assertThat(keyGenCases).isNotEmpty()
        for (tc in keyGenCases) {
            val d = tc.hex("d")
            val z = tc.hex("z")
            val expectedEk = tc.hex("ek")
            val expectedDk = tc.hex("dk")
            assertThat(expectedEk.size).isEqualTo(expectedEkSize)
            assertThat(expectedDk.size).isEqualTo(expectedDkSize)

            val gen = MLKEMKeyPairGenerator()
            gen.init(MLKEMKeyGenerationParameters(SequentialRandom(d, z), params))
            val pair = gen.generateKeyPair()
            val pub = pair.public as MLKEMPublicKeyParameters
            val priv = pair.private as MLKEMPrivateKeyParameters
            assertThat(pub.encoded).isEqualTo(expectedEk)
            assertThat(priv.encoded).isEqualTo(expectedDk)
        }

        val encapCases = root.array("encap")
        assertThat(encapCases).isNotEmpty()
        for (tc in encapCases) {
            val ek = tc.hex("ek")
            val m = tc.hex("m")
            val expectedCt = tc.hex("c")
            val expectedK = tc.hex("k")
            assertThat(expectedCt.size).isEqualTo(expectedCtSize)
            assertThat(expectedK.size).isEqualTo(32)

            val pub = MLKEMPublicKeyParameters(params, ek)
            val encap = MLKEMGenerator(SecureRandom()).internalGenerateEncapsulated(pub, m)
            assertThat(encap.encapsulation).isEqualTo(expectedCt)
            assertThat(encap.secret).isEqualTo(expectedK)
        }

        val decapCases = root.array("decap")
        assertThat(decapCases.size).isAtLeast(4)
        var passCount = 0
        var implicitRejectCount = 0
        for (tc in decapCases) {
            val dk = tc.hex("dk")
            val ct = tc.hex("c")
            val expectedK = tc.hex("k")
            val testPassed = tc.bool("testPassed")

            val priv = MLKEMPrivateKeyParameters(params, dk)
            val extracted = MLKEMExtractor(priv).extractSecret(ct)
            // FIPS 203 implicit rejection yields the pseudorandom shared secret on modified ciphertext.
            assertThat(extracted).isEqualTo(expectedK)
            if (testPassed) passCount++ else implicitRejectCount++
        }
        assertThat(passCount).isAtLeast(1)
        assertThat(implicitRejectCount).isAtLeast(1)
    }

    private fun loadAcvpJson(resourcePath: String): JsonObjectView {
        val stream =
            checkNotNull(javaClass.classLoader?.getResourceAsStream(resourcePath)) {
                "Missing ACVP vector resource: $resourcePath"
            }
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val parsed = MiniJsonParser(text).parseValue()
        @Suppress("UNCHECKED_CAST")
        return JsonObjectView(parsed as Map<String, Any?>)
    }

    private class SingleShotRandom(
        private val bytes: ByteArray,
    ) : SecureRandom() {
        private var consumed = false

        override fun nextBytes(target: ByteArray) {
            check(!consumed) { "SingleShotRandom consumed more than once" }
            check(target.size == bytes.size) { "Expected ${bytes.size} bytes, got ${target.size}" }
            System.arraycopy(bytes, 0, target, 0, bytes.size)
            consumed = true
        }
    }

    private class SequentialRandom(
        private vararg val chunks: ByteArray,
    ) : SecureRandom() {
        private var index = 0

        override fun nextBytes(target: ByteArray) {
            check(index < chunks.size) { "SequentialRandom exhausted at call $index" }
            val chunk = chunks[index++]
            check(target.size == chunk.size) { "Expected ${chunk.size} bytes, got ${target.size}" }
            System.arraycopy(chunk, 0, target, 0, chunk.size)
        }
    }

    private class JsonObjectView(
        private val map: Map<String, Any?>,
    ) {
        fun array(key: String): List<JsonObjectView> {
            @Suppress("UNCHECKED_CAST")
            val list = map[key] as? List<Map<String, Any?>> ?: emptyList()
            return list.map { JsonObjectView(it) }
        }

        fun hex(key: String): ByteArray {
            val raw = (map[key] as? String).orEmpty()
            return decodeHex(raw)
        }

        fun bool(key: String): Boolean = map[key] as? Boolean ?: false

        private fun decodeHex(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "Odd hex length: ${hex.length}" }
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                require(hi >= 0 && lo >= 0) { "Invalid hex character in $hex" }
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }

    private class MiniJsonParser(
        private val src: String,
    ) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            return when (val c = peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected char '$c' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                out[key] = parseValue()
                skipWs()
                when (val next = src[pos++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> error("Expected ',' or '}' at ${pos - 1}, got '$next'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue())
                skipWs()
                when (val next = src[pos++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> error("Expected ',' or ']' at ${pos - 1}, got '$next'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> sb.append(parseEscape())
                    else -> sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseEscape(): Char {
            val esc = src[pos++]
            return when (esc) {
                '"', '\\', '/' -> esc
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    val code = src.substring(pos, pos + 4).toInt(16)
                    pos += 4
                    code.toChar()
                }
                else -> error("Invalid escape \\$esc")
            }
        }

        private fun parseBoolean(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4
                true
            } else if (src.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                error("Invalid boolean at $pos")
            }
        }

        private fun parseNull(): Any? {
            check(src.startsWith("null", pos)) { "Invalid null at $pos" }
            pos += 4
            return null
        }

        private fun parseNumber(): Long {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            return src.substring(start, pos).toLong()
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun peek(): Char = src[pos]

        private fun expect(c: Char) {
            check(src[pos] == c) { "Expected '$c' at $pos, got '${src[pos]}'" }
            pos++
        }
    }
}
