package top.jwyihao.ledgercapture.crypto

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class WireEnvelopeCryptoTest {

    @Test
    fun roundTripEncryptAndDecryptAndVerifyHmac() {
        val (serverPriv, serverPub) = WireEnvelopeCrypto.generateX25519KeyPair()
        val hmacSecret = WireEnvelopeCrypto.hexToBytes(
            "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        )
        val kid = "k20261208-abcd1234"
        val bearer = "test-bearer-token-value"
        val eventHash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "com.tencent.mm",
            capturedAtMs = 1796707660000L,
            rawPayload = """{"money":38.50,"shopName":"瑞幸咖啡"}""",
        )
        assertEquals(64, eventHash.length)

        val batch = RawEventBatchPayload(
            deviceId = "android-unit-test",
            sentAtMs = 1796707663000L,
            events = listOf(
                RawEventWireItem(
                    eventHash = eventHash,
                    source = WireContract.SOURCE_AUTO_HOOK,
                    appPkg = "com.tencent.mm",
                    capturedAtMs = 1796707660000L,
                    rawPayload = """{"money":38.50,"shopName":"瑞幸咖啡"}""",
                    meta = JsonObject().apply { addProperty("test", true) },
                    attachmentB64 = null,
                    attachmentMime = null,
                )
            ),
        )

        val signed = WireEnvelopeCrypto.buildSignedEncryptedRequest(
            batchPayload = batch,
            kid = kid,
            serverPubRaw = serverPub,
            bearerToken = bearer,
            hmacSecretBytes = hmacSecret,
            timestampSec = 1796707663L,
        )

        assertEquals(32, signed.nonceHex.length)
        assertEquals(64, signed.signatureHex.length)
        assertEquals("Bearer $bearer", signed.authorizationHeader)

        assertTrue(
            WireEnvelopeCrypto.verifyHmacSignatureHex(
                hmacSecretBytes = hmacSecret,
                timestampSec = signed.timestampSec,
                nonceHex = signed.nonceHex,
                rawBodyBytes = signed.bodyBytes,
                providedSignatureHex = signed.signatureHex,
            )
        )

        val decrypted = WireEnvelopeCrypto.decryptEnvelope(
            envelope = signed.envelope,
            serverPrivRaw = serverPriv,
            timestampSec = signed.timestampSec,
            nonceHex = signed.nonceHex,
        )
        val parsed = WireEnvelopeCrypto.gson.fromJson(decrypted, RawEventBatchPayload::class.java)
        assertEquals("android-unit-test", parsed.deviceId)
        assertEquals(1, parsed.events.size)
        assertEquals(eventHash, parsed.events[0].eventHash)
        assertEquals("""{"money":38.50,"shopName":"瑞幸咖啡"}""", parsed.events[0].rawPayload)
    }

    @Test
    fun verifyExactTrackAWireContractV1Vector() {
        // Test vector from Track A personal-ledger/docs/wire_contract_v1.json
        val kid = "test-kid-v1"
        val hmacSecret = WireEnvelopeCrypto.decodeKeyMaterial(
            "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf", 32
        )
        val hmacFromB64u = WireEnvelopeCrypto.decodeHmacSecret(
            "oKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr8"
        )
        assertArrayEquals(hmacSecret, hmacFromB64u)

        val serverPriv = WireEnvelopeCrypto.decodeKeyMaterial(
            "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f", 32
        )
        val serverPubExpected = WireEnvelopeCrypto.decodeKeyMaterial(
            "358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd166254", 32
        )
        assertArrayEquals(serverPubExpected, WireEnvelopeCrypto.x25519PublicFromPrivate(serverPriv))
        assertEquals("NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlQ", WireEnvelopeCrypto.b64uEncode(serverPubExpected))

        val ephPriv = WireEnvelopeCrypto.decodeKeyMaterial(
            "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f", 32
        )
        val ephPubExpected = WireEnvelopeCrypto.decodeKeyMaterial(
            "79a631eede1bf9c98f12032cdeadd0e7a079398fc786b88cc846ec89af85a51a", 32
        )
        assertArrayEquals(ephPubExpected, WireEnvelopeCrypto.x25519PublicFromPrivate(ephPriv))
        assertEquals("eaYx7t4b-cmPEgMs3q3Q56B5OY_HhriMyEbsia-FpRo", WireEnvelopeCrypto.b64uEncode(ephPubExpected))

        val shared = WireEnvelopeCrypto.x25519SharedSecret(ephPriv, serverPubExpected)
        assertEquals(
            "04c304fb1ca83cee75e206344231f33797e07d9929db670994b7c6fbeb1dc255",
            WireEnvelopeCrypto.bytesToHex(shared),
        )

        val aesKey = WireEnvelopeCrypto.deriveAesKey(shared, ephPubExpected, serverPubExpected)
        assertEquals(
            "607c3331c9fff459ea10c4db7ce9cb5d201c7c9243e27e59138433f483d16d79",
            WireEnvelopeCrypto.bytesToHex(aesKey),
        )

        // Verify decrypting the exact raw HTTP body produced by Python Track A
        val ts = 1796707663L
        val nonce = "9f8e7d6c5b4a39281716151413121110"
        val expectedSig = "0ac90f76920069289d26d95bca15a8473453de6e360aada8b3ce9dc9ac2c0464"
        val rawBodyFromPython = """{"v":1,"kid":"test-kid-v1","epk":"eaYx7t4b-cmPEgMs3q3Q56B5OY_HhriMyEbsia-FpRo","nonce":"AAECAwQFBgcICQoL","ct":"EPwm9HNyQcNRJvMaSspZIzPERVAefwvCQtKodX9PFDMKSAVrXqZEhA1i2mIGBgrc8no53jP57cVx4W1IufhWGBjViCeSKh-Tar0i__8FKpA-rFQvWBsOHgV3Q80nf_Nxi-Gn0lNV3Dnf5Xkrea7m2IHLy01rPGrCEIw2UhwZvP75j_i3P6TaquT_N8UqXaeLBKZi6pc2SqvEBu_X2izGJ5oVrjsDokfVl8Uj9PCLvzGdfOHeP15xpdAfL0MFsj2FobZW-pvNjLjPwPRO7Fz-qPfs0HwMa4zGqASs2rN-Ebz2tmcdMPw8oTa39dfEqlkkW0N4l98R1uHrKRWapQmln8byKBu0F2oV0WH9tZuZAEdY2bocyaUnvu2bkdQvi9is1MVP3v_1OYf9c3jh7jNXRZ2NIZQpS1XZU_H8IWdZFHOrtVpjnO2w-8BPFH2vrVs__XQisn0acEOy6A"}"""

        assertEquals(
            "54afe57c0d20c1ab53537c902469173ab04774ceea2b94287928ac088b1123d4",
            WireEnvelopeCrypto.sha256Hex(rawBodyFromPython.toByteArray(Charsets.UTF_8)),
        )
        assertTrue(
            WireEnvelopeCrypto.verifyHmacSignatureHex(
                hmacSecretBytes = hmacSecret,
                timestampSec = ts,
                nonceHex = nonce,
                rawBodyBytes = rawBodyFromPython.toByteArray(Charsets.UTF_8),
                providedSignatureHex = expectedSig,
            )
        )

        val envelope = WireEnvelopeCrypto.gson.fromJson(rawBodyFromPython, WireEnvelope::class.java)
        val decrypted = WireEnvelopeCrypto.decryptEnvelope(envelope, serverPriv, ts, nonce)
        val expectedPlaintext = """{"device_id":"android-test-device-001","sent_at_ms":1796707663000,"events":[{"event_hash":"305e10453577c8371cdb872e120f1662649d150bbc2eff62b81827851f1d4926","source":"auto_hook","app_pkg":"com.tencent.mm","captured_at_ms":1796707660000,"raw_payload":"{\"money\":38.50,\"shopName\":\"瑞幸咖啡\",\"shopItem\":\"生椰拿铁\"}","meta":{"rule":"wechat_pay_v1","test":true},"attachment_b64":null,"attachment_mime":null}]}"""
        assertEquals(expectedPlaintext, decrypted)

        // Also test live file if Track A repo is present on this machine
        val trackAFile = File("/root/dev/projects/personal-ledger/docs/wire_contract_v1.json")
        if (trackAFile.exists()) {
            val doc = JsonParser.parseString(trackAFile.readText(Charsets.UTF_8)).asJsonObject
            val liveRawBody = doc.get("raw_http_body_utf8").asString
            val liveHeaders = doc.getAsJsonObject("headers")
            val liveTs = liveHeaders.get("X-Timestamp").asString.toLong()
            val liveNonce = liveHeaders.get("X-Nonce").asString
            val liveSig = liveHeaders.get("X-Signature").asString
            assertTrue(
                WireEnvelopeCrypto.verifyHmacSignatureHex(
                    hmacSecret, liveTs, liveNonce, liveRawBody.toByteArray(Charsets.UTF_8), liveSig
                )
            )
            val liveEnv = WireEnvelopeCrypto.gson.fromJson(liveRawBody, WireEnvelope::class.java)
            val liveDecrypted = WireEnvelopeCrypto.decryptEnvelope(liveEnv, serverPriv, liveTs, liveNonce)
            assertEquals(doc.getAsJsonObject("intermediates").get("plaintext_utf8").asString, liveDecrypted)
        }
    }

    @Test
    fun tamperedAadOrCiphertextMustFail() {
        val (serverPriv, serverPub) = WireEnvelopeCrypto.generateX25519KeyPair()
        val envelope = WireEnvelopeCrypto.encryptToEnvelope(
            plaintextUtf8 = """{"hello":"world"}""",
            kid = "k1",
            serverPubRaw = serverPub,
            timestampSec = 1700000000L,
            nonceHex = "0123456789abcdef0123456789abcdef",
        )

        // Wrong timestamp in AAD must fail GCM tag verification
        try {
            WireEnvelopeCrypto.decryptEnvelope(envelope, serverPriv, 1700000001L, "0123456789abcdef0123456789abcdef")
            fail("Expected GCM authentication failure for mismatched timestamp")
        } catch (_: Exception) {
            // expected
        }

        // Wrong nonce in AAD must fail GCM tag verification
        try {
            WireEnvelopeCrypto.decryptEnvelope(envelope, serverPriv, 1700000000L, "fedcba9876543210fedcba9876543210")
            fail("Expected GCM authentication failure for mismatched nonce")
        } catch (_: Exception) {
            // expected
        }

        // Tampered ciphertext byte must fail
        val ctBytes = WireEnvelopeCrypto.b64uDecode(envelope.ct)
        ctBytes[0] = (ctBytes[0].toInt() xor 0xFF).toByte()
        val tampered = envelope.copy(ct = WireEnvelopeCrypto.b64uEncode(ctBytes))
        try {
            WireEnvelopeCrypto.decryptEnvelope(tampered, serverPriv, 1700000000L, "0123456789abcdef0123456789abcdef")
            fail("Expected GCM authentication failure for tampered ciphertext")
        } catch (_: Exception) {
            // expected
        }
    }

    @Test
    fun pairingConfigParsesTrackAExportFormat() {
        val json = """
            {
              "v": 1,
              "endpoint": "https://ingest.jwyihao.top/api/v1/raw-events",
              "kid": "k20261208-1a2b3c4d",
              "bearer_token": "tok_secret_123",
              "hmac_secret_b64u": "oKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr8",
              "server_pub_b64u": "NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlQ"
            }
        """.trimIndent()
        val parsed = PairingConfig.parseJson(json).getOrThrow()
        assertEquals("https://ingest.jwyihao.top/api/v1/raw-events", parsed.primaryEndpoint)
        assertEquals("k20261208-1a2b3c4d", parsed.kid)
        assertEquals("tok_secret_123", parsed.bearerToken)
        assertEquals("oKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr8", parsed.hmacSecret)
        assertEquals("NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlQ", parsed.serverPublicKey)
        assertTrue(parsed.validate().isSuccess)

        // Invalid public key length fails validation
        val bad = PairingConfig.parseJson(
            """{"endpoint":"https://x.test","kid":"k1","bearer_token":"t","hmac_secret_b64u":"abc","server_pub_b64u":"AAAA"}"""
        )
        assertTrue(bad.isFailure)
    }

    @Test
    fun ingestResponseParsesCountsAndArrays() {
        val trackAResp = IngestResponse.parse(
            JsonParser.parseString("""{"ok":true,"accepted":2,"duplicates":1,"event_ids":[10,11]}""")
        )
        assertTrue(trackAResp.ok)
        assertEquals(2, trackAResp.acceptedCount)
        assertEquals(1, trackAResp.duplicateCount)

        val hashListResp = IngestResponse.parse(
            JsonParser.parseString("""{"ok":true,"accepted":["aaa"],"duplicates":["bbb"]}""")
        )
        assertTrue(hashListResp.ok)
        assertEquals(setOf("aaa"), hashListResp.acceptedHashes)
        assertEquals(setOf("bbb"), hashListResp.duplicateHashes)
    }

    @Test
    fun canonicalEventHashDiffersWithAttachment() {
        val h1 = WireEnvelopeCrypto.computeCanonicalEventHash("ui_tree", "com.taobao.taobao", 1000L, "{}")
        val h2 = WireEnvelopeCrypto.computeCanonicalEventHash("ui_tree", "com.taobao.taobao", 1000L, "{}")
        val h3 = WireEnvelopeCrypto.computeCanonicalEventHash(
            "screenshot", "com.taobao.taobao", 1000L, "{}", byteArrayOf(1, 2, 3)
        )
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
        assertFalse(h1.any { it.isUpperCase() })
    }

    @Test
    fun liveBidirectionalInteropWithTrackAPythonDecryptEnvelope() {
        val trackAVenvPython = File("/root/dev/projects/personal-ledger/.venv/bin/python")
        val trackARepo = File("/root/dev/projects/personal-ledger")
        if (!trackAVenvPython.exists() || !File(trackARepo, "personal_ledger/crypto_envelope.py").exists()) {
            return
        }

        val (serverPriv, serverPub) = WireEnvelopeCrypto.generateX25519KeyPair()
        val hmacSecret = WireEnvelopeCrypto.hexToBytes(
            "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff"
        )
        val kid = "k-kotlin-to-python"
        val rawPayload = """{"shop":"星巴克","amount":36.00,"order_id":"ORDER-20261208-01"}"""
        val evHash = WireEnvelopeCrypto.computeCanonicalEventHash(
            source = WireContract.SOURCE_AUTO_HOOK,
            appPkg = "com.tencent.mm",
            capturedAtMs = 1796707700000L,
            rawPayload = rawPayload,
        )
        val batch = RawEventBatchPayload(
            deviceId = "android-junit-interop",
            sentAtMs = 1796707701000L,
            events = listOf(
                RawEventWireItem(
                    eventHash = evHash,
                    source = WireContract.SOURCE_AUTO_HOOK,
                    appPkg = "com.tencent.mm",
                    capturedAtMs = 1796707700000L,
                    rawPayload = rawPayload,
                    meta = JsonObject().apply { addProperty("interop", "kotlin->python") },
                )
            ),
        )
        val signed = WireEnvelopeCrypto.buildSignedEncryptedRequest(
            batchPayload = batch,
            kid = kid,
            serverPubRaw = serverPub,
            bearerToken = "tok-interop",
            hmacSecretBytes = hmacSecret,
            timestampSec = 1796707701L,
        )

        val pyScript = """
            import json, sys
            sys.path.insert(0, '/root/dev/projects/personal-ledger')
            from personal_ledger.crypto_envelope import decrypt_envelope, verify_http_signature, b64u_decode
            req = json.loads(sys.stdin.read())
            hmac_secret = b64u_decode(req['hmac_secret_b64u'])
            server_priv = b64u_decode(req['server_priv_b64u'])
            raw_body = req['raw_body'].encode('utf-8')
            assert verify_http_signature(hmac_secret, req['ts'], req['nonce'], raw_body, req['sig'])
            opened = decrypt_envelope(
                json.loads(req['raw_body']),
                server_priv_raw=server_priv,
                expected_kid=req['kid'],
                x_timestamp=req['ts'],
                x_nonce=req['nonce'],
            )
            print(json.dumps(opened, ensure_ascii=False))
        """.trimIndent()

        val proc = ProcessBuilder(trackAVenvPython.absolutePath, "-c", pyScript)
            .redirectErrorStream(true)
            .start()
        val stdinObj = JsonObject().apply {
            addProperty("hmac_secret_b64u", WireEnvelopeCrypto.b64uEncode(hmacSecret))
            addProperty("server_priv_b64u", WireEnvelopeCrypto.b64uEncode(serverPriv))
            addProperty("raw_body", signed.bodyUtf8)
            addProperty("ts", signed.timestampSec.toString())
            addProperty("nonce", signed.nonceHex)
            addProperty("sig", signed.signatureHex)
            addProperty("kid", kid)
        }
        proc.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(stdinObj.toString()) }
        val output = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        val exitCode = proc.waitFor()
        assertEquals("Python Track A decrypt_envelope failed: $output", 0, exitCode)

        val opened = JsonParser.parseString(output).asJsonObject
        assertEquals("android-junit-interop", opened.get("device_id").asString)
        assertEquals(evHash, opened.getAsJsonArray("events")[0].asJsonObject.get("event_hash").asString)
        assertEquals(rawPayload, opened.getAsJsonArray("events")[0].asJsonObject.get("raw_payload").asString)
    }
}
