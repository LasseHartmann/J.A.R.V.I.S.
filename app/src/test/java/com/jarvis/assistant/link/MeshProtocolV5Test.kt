package com.jarvis.assistant.link

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.ConversationTurn
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisVoiceProfile
import com.jarvis.assistant.agent.MeshCrdtMerge
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshGlobalConfigRecord
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.PersonaStyle
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.assist.ActiveRemoteTarget
import com.jarvis.assistant.assist.RemoteControlPolicy
import com.jarvis.assistant.tools.MeshHandoffMediaTool
import com.jarvis.assistant.tools.MeshIntercomAnnounceTool
import com.jarvis.assistant.tools.MeshListRemoteToolsTool
import com.jarvis.assistant.tools.MeshRemoteSessionTool
import com.jarvis.assistant.tools.MeshRemoteTool
import com.jarvis.assistant.tools.ToolParam
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MeshProtocolV5Test {

    @Test
    fun parsesMeshV2AndLegacyPairV1QrUris() {
        val ek = MeshCrypto.generateMeshSecret()
        val meshUri = MeshQrGenerator.buildMeshQrUri(
            host = "192.0.2.10",
            vpnHost = "100.64.0.5",
            port = 8765,
            mdnsHost = "workstation.local",
            token = "tok_secret_123",
            ephemeralKeyB64 = ek,
            meshId = "mesh_a1b2c3d4e5f6",
            hostDeviceId = "dev_112233445566",
            displayName = "Desk PC",
            deviceType = "desktop",
            platform = "windows"
        )
        assertTrue(meshUri.startsWith("jarvis-mesh://v2?"))

        val parsedV2 = JarvisPcLinkClient.parsePairingUri(meshUri)
        assertNotNull(parsedV2)
        assertTrue(parsedV2!!.isMeshV2)
        assertEquals("192.0.2.10", parsedV2.host)
        assertEquals("100.64.0.5", parsedV2.vpnHost)
        assertEquals(8765, parsedV2.port)
        assertEquals("http://192.0.2.10:8765", parsedV2.baseUrl)
        assertEquals("http://100.64.0.5:8765", parsedV2.vpnBaseUrl)
        assertEquals("workstation.local", parsedV2.mdnsHost)
        assertEquals("tok_secret_123", parsedV2.token)
        assertEquals(ek, parsedV2.ephemeralKeyB64)
        assertEquals("mesh_a1b2c3d4e5f6", parsedV2.meshId)
        assertEquals("dev_112233445566", parsedV2.pcId)
        assertEquals("Desk PC", parsedV2.displayName)
        assertEquals("desktop", parsedV2.deviceType)
        assertEquals("windows", parsedV2.platform)

        val legacyUri = "jarvis-pair://v1?host=192.0.2.20&port=8765&mdns=pc.local&tok=legacy_tok&ek=$ek&id=pc_001"
        val parsedV1 = JarvisPcLinkClient.parsePairingUri(legacyUri)
        assertNotNull(parsedV1)
        assertFalse(parsedV1!!.isMeshV2)
        assertEquals("192.0.2.20", parsedV1.host)
        assertEquals(8765, parsedV1.port)
        assertEquals("pc.local", parsedV1.mdnsHost)
        assertEquals("legacy_tok", parsedV1.token)
        assertEquals(ek, parsedV1.ephemeralKeyB64)
        assertEquals("pc_001", parsedV1.pcId)
    }

    @Test
    fun globalConfigAes256GcmEncryptDecryptRoundTrip() {
        val secret = MeshCrypto.generateMeshSecret()
        assertEquals(32, MeshCrypto.decodeUrlSafeBase64(secret).size)

        val source = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "AIza-test-key-999",
            geminiModel = "gemini-4-neon",
            openAiApiKey = "sk-test-123",
            openAiBaseUrl = "https://api.example.com/v1",
            openAiModel = "gpt-test",
            voiceProfile = JarvisVoiceProfile.ORUS,
            personaStyle = PersonaStyle.CONCISE_TACTICAL,
            languageMode = JarvisLanguageMode.ENGLISH_ONLY,
            userTitle = "Commander",
            hudColorTheme = HudColorTheme.ARC_FROST,
            homeAssistantUrl = "http://homeassistant.local:8123",
            homeAssistantToken = "ha_token_xyz",
            alexaVoiceMonkeyToken = "vm_token_abc",
            alexaDefaultDevice = "office-speaker",
            alexaWebhookUrl = "https://hooks.example.com/alexa",
            customSystemNotes = "Keep replies crisp.",
            meshSecret = secret
        )

        val encrypted = MeshCrypto.encryptGlobalConfig(source, updatedAtMs = 1_764_860_000_000L)
        assertNotNull(encrypted)
        assertFalse(encrypted!!.iv.contains("="))
        assertFalse(encrypted.ciphertext.contains("="))
        assertEquals(12, MeshCrypto.decodeUrlSafeBase64(encrypted.iv).size)

        val decrypted = MeshCrypto.decryptAesGcm(secret, encrypted.iv, encrypted.ciphertext)
        assertNotNull(decrypted)

        val applied = MeshCrypto.applyGlobalConfigPlaintext(
            current = JarvisSettings(meshSecret = secret),
            plaintext = decrypted!!,
            updatedAtMs = encrypted.updatedAtMs
        )
        assertEquals(AiProvider.GEMINI, applied.provider)
        assertEquals("AIza-test-key-999", applied.geminiApiKey)
        assertEquals("gemini-4-neon", applied.geminiModel)
        assertEquals("sk-test-123", applied.openAiApiKey)
        assertEquals("https://api.example.com/v1", applied.openAiBaseUrl)
        assertEquals("gpt-test", applied.openAiModel)
        assertEquals(JarvisVoiceProfile.ORUS, applied.voiceProfile)
        assertEquals(PersonaStyle.CONCISE_TACTICAL, applied.personaStyle)
        assertEquals(JarvisLanguageMode.ENGLISH_ONLY, applied.languageMode)
        assertEquals("Commander", applied.userTitle)
        assertEquals(HudColorTheme.ARC_FROST, applied.hudColorTheme)
        assertEquals("http://homeassistant.local:8123", applied.homeAssistantUrl)
        assertEquals("ha_token_xyz", applied.homeAssistantToken)
        assertEquals("vm_token_abc", applied.alexaVoiceMonkeyToken)
        assertEquals("office-speaker", applied.alexaDefaultDevice)
        assertEquals("https://hooks.example.com/alexa", applied.alexaWebhookUrl)
        assertEquals("Keep replies crisp.", applied.customSystemNotes)
        assertEquals(1_764_860_000_000L, applied.meshGlobalConfigUpdatedAtMs)

        // Wrong key must fail cleanly
        val wrongSecret = MeshCrypto.generateMeshSecret()
        assertNull(MeshCrypto.decryptAesGcm(wrongSecret, encrypted.iv, encrypted.ciphertext))
    }

    @Test
    fun crdtMeshDevicesLwwMergeAndSelfEditAdoption() {
        val selfId = "dev_aabbccddeeff"
        val pcId = "dev_112233445566"

        val localSelf = MeshDeviceRecord(
            deviceId = selfId,
            displayName = "Original Phone",
            deviceType = "phone",
            platform = "android",
            perDeviceSettingsJson = MeshPerDeviceSettings(
                wakeWordEnabled = true,
                ttsEnabled = true,
                showOverlayCaptions = false,
                liveClipboardAutoSync = false,
                safetyMode = SafetyMode.AUTONOMOUS.name
            ).toJson().toString(),
            updatedAtMs = 1_000L
        )
        val localPc = MeshDeviceRecord(
            deviceId = pcId,
            displayName = "Desk PC",
            deviceType = "desktop",
            platform = "windows",
            updatedAtMs = 2_000L
        )

        // 1. Stale remote update for PC must NOT overwrite newer local PC record
        val stalePc = localPc.copy(displayName = "Old Name", updatedAtMs = 1_500L)
        // 2. Newer remote edit targeting Self from another device MUST adopt!
        val remoteSelfEdit = localSelf.copy(
            displayName = "Work Tablet",
            deviceType = "tablet",
            perDeviceSettingsJson = MeshPerDeviceSettings(
                wakeWordEnabled = false,
                ttsEnabled = false,
                showOverlayCaptions = true,
                liveClipboardAutoSync = true,
                safetyMode = SafetyMode.STRICT.name
            ).toJson().toString(),
            updatedAtMs = 3_000L
        )

        val merged = MeshCrdtMerge.mergeDevices(
            localById = mapOf(selfId to localSelf, pcId to localPc),
            remoteList = listOf(stalePc, remoteSelfEdit),
            selfDeviceId = selfId
        )

        assertEquals("Desk PC", merged.merged[pcId]?.displayName)
        assertEquals("Work Tablet", merged.merged[selfId]?.displayName)
        assertEquals("tablet", merged.merged[selfId]?.deviceType)
        assertNotNull(merged.updatedSelfRecord)

        val updatedSettings = MeshCrypto.applyRemoteSelfDeviceUpdate(
            current = JarvisSettings(deviceId = selfId, deviceName = "Original Phone", deviceType = "phone"),
            remote = merged.updatedSelfRecord!!
        )
        assertEquals("Work Tablet", updatedSettings.deviceName)
        assertEquals("tablet", updatedSettings.deviceType)
        assertFalse(updatedSettings.wakeWordEnabled)
        assertFalse(updatedSettings.ttsEnabled)
        assertTrue(updatedSettings.showOverlayCaptions)
        assertTrue(updatedSettings.liveClipboardAutoSync)
        assertEquals(SafetyMode.STRICT, updatedSettings.safetyMode)

        // Global config LWW check
        val oldGc = MeshGlobalConfigRecord(updatedAtMs = 100L, iv = "a", ciphertext = "b")
        val newerGc = MeshGlobalConfigRecord(updatedAtMs = 200L, iv = "c", ciphertext = "d")
        assertTrue(MeshCrdtMerge.shouldAdoptGlobalConfig(oldGc, newerGc))
        assertFalse(MeshCrdtMerge.shouldAdoptGlobalConfig(newerGc, oldGc))
    }

    @Test
    fun loopFreeMsgIdDeduplicationHonors60SecondWindow() {
        var nowMs = 10_000L
        val dedup = MeshMsgDeduplicator(ttlMs = 60_000L, clock = { nowMs })

        assertTrue(dedup.checkAndRecord("m_001"))
        assertFalse(dedup.checkAndRecord("m_001")) // Duplicate dropped
        assertTrue(dedup.checkAndRecord("m_002"))  // Distinct accepted
        assertTrue(dedup.checkAndRecord(""))       // Legacy blank msg_id accepted
        assertTrue(dedup.checkAndRecord(null))

        nowMs += 59_999L
        assertFalse(dedup.checkAndRecord("m_001")) // Still inside 60s window

        nowMs += 2L // Past 60s TTL
        assertTrue(dedup.checkAndRecord("m_001"))
    }

    @Test
    fun defaultSafetyAndPrivacyPoliciesEnforced() {
        val defaults = JarvisSettings()
        assertFalse(defaults.liveClipboardAutoSync)
        assertFalse(defaults.showOverlayCaptions)
        assertTrue(defaults.conversationContinuityEnabled)

        val pdsDefaults = MeshPerDeviceSettings()
        assertFalse(pdsDefaults.liveClipboardAutoSync)
        assertFalse(pdsDefaults.showOverlayCaptions)
        assertFalse(pdsDefaults.hotkeyEnabled)
        assertTrue(pdsDefaults.conversationContinuityEnabled)
    }

    @Test
    fun selfAwarenessPersonaInjectsCurrentDeviceAndMeshPeers() {
        val settings = JarvisSettings(
            deviceId = "dev_self123456",
            deviceName = "Pocket Phone",
            deviceType = "phone"
        )
        val peers = listOf(
            MeshDeviceRecord(
                deviceId = "dev_desk111111",
                displayName = "Studio Desktop",
                deviceType = "desktop",
                platform = "windows",
                capabilities = listOf("screen_vision", "powershell", "local_host"),
                batteryPct = -1,
                online = true
            ),
            MeshDeviceRecord(
                deviceId = "dev_ipad222222",
                displayName = "Lounge Pad",
                deviceType = "tablet",
                platform = "ipados",
                capabilities = listOf("apple_calendar", "clipboard"),
                batteryPct = 78,
                charging = true,
                online = false
            )
        )

        val prompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery: 92%",
            memories = emptyList(),
            hasIrBlaster = true,
            pcLinked = true,
            meshDevices = peers
        )

        assertTrue(prompt.contains("## Current Device (Self)"))
        assertTrue(prompt.contains("Pocket Phone"))
        assertTrue(prompt.contains("Type: phone"))
        assertTrue(prompt.contains("Platform: android"))
        assertTrue(prompt.contains("dev_self123456"))
        assertTrue(prompt.contains("ir_blaster"))
        assertTrue(prompt.contains("## Connected Mesh Devices"))
        assertTrue(prompt.contains("Studio Desktop [desktop / windows] — ONLINE"))
        assertTrue(prompt.contains("Lounge Pad [tablet / ipados] — OFFLINE"))
        assertTrue(prompt.contains("78%, charging"))
        assertTrue(prompt.contains("mesh_device_action"))
        assertTrue(prompt.contains("mesh_list_devices"))
        assertTrue(prompt.contains("mesh_rename_device"))

        // Without IR blaster, ir_blaster must NOT appear
        val noIrPrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery: 92%",
            memories = emptyList(),
            hasIrBlaster = false,
            pcLinked = false
        )
        assertFalse(noIrPrompt.contains("ir_blaster"))
        assertFalse(noIrPrompt.contains("control_ir_device"))
        assertFalse(noIrPrompt.contains("pc_bridge_action"))
    }

    @Test
    fun networkClassifierAndTargetResolverWorkAcrossNDevices() {
        assertTrue(MeshNetworkInfo.isCgnatOrTailscaleIpv4("100.64.0.1"))
        assertTrue(MeshNetworkInfo.isCgnatOrTailscaleIpv4("100.127.255.254"))
        assertFalse(MeshNetworkInfo.isCgnatOrTailscaleIpv4("100.63.0.1"))
        assertFalse(MeshNetworkInfo.isCgnatOrTailscaleIpv4("100.128.0.1"))
        assertTrue(MeshNetworkInfo.isPrivateLanIpv4("192.168.1.42"))
        assertTrue(MeshNetworkInfo.isPrivateLanIpv4("10.0.0.12"))
        assertTrue(MeshNetworkInfo.isPrivateLanIpv4("172.16.5.9"))
        assertFalse(MeshNetworkInfo.isPrivateLanIpv4("8.8.8.8"))

        val self = MeshDeviceRecord("dev_self", "Main Phone", "phone", "android", online = true, isSelf = true)
        val desk = MeshDeviceRecord("dev_desk", "Office Desktop", "desktop", "windows", online = true)
        val tab = MeshDeviceRecord("dev_tab", "Media Tablet", "tablet", "ipados", online = false)
        val all = listOf(self, desk, tab)

        assertEquals(listOf(self), MeshTargetResolver.resolve("self", "dev_self", all))
        assertEquals(listOf(desk), MeshTargetResolver.resolve("office", "dev_self", all))
        assertEquals(listOf(tab), MeshTargetResolver.resolve("tablet", "dev_self", all))
        assertEquals(listOf(desk, tab), MeshTargetResolver.resolve("others", "dev_self", all))
        assertEquals(3, MeshTargetResolver.resolve("all", "dev_self", all).size)
    }

    @Test
    fun embeddedHostServerHandlesHealthBootstrapAndRfc6455WebSocket() {
        // RFC 6455 §1.3 official test vector
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            AndroidMeshHostServer.computeWebSocketAccept("dGhlIHNhbXBsZSBub25jZQ==")
        )

        val token = "mesh_test_tok"
        val receivedOnServer = AtomicReference<String>("")
        val wsEchoLatch = CountDownLatch(1)
        val clientReceived = AtomicReference<String>("")

        val server = AndroidMeshHostServer(
            context = null,
            preferredPort = 0,
            tokenValidator = { it == token },
            healthInfoProvider = { JSONObject().put("ok", true).put("protocol", "5.0.0") },
            onPairBootstrap = { incoming ->
                JSONObject()
                    .put("mesh_id", "mesh_host999")
                    .put("echo_name", incoming.optString("display_name"))
            },
            onHttpAction = { body ->
                true to JSONObject().put("ok", true).put("message", "ran ${body.optString("action")}")
            },
            onWsConnected = { /* wait for client message */ },
            onWsMessage = { session, text ->
                receivedOnServer.set(text)
                session.sendText(JSONObject().put("type", "ack").put("echo", text).toString())
            },
            onWsClosed = {}
        )

        val port = server.start()
        assertTrue(port > 0)
        val client = OkHttpClient()
        try {
            // 1. GET /health
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/health").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = JSONObject(resp.body!!.string())
                assertTrue(body.getBoolean("ok"))
                assertEquals("5.0.0", body.getString("protocol"))
            }

            // 2. POST /pair/bootstrap (AES-256-GCM bidirectional exchange)
            val ek = server.getOrRotateEphemeralKey(forceNew = true)
            val (iv, ct) = MeshCrypto.encryptAesGcm(ek, JSONObject().put("display_name", "Test Pad"))
            val postBody = JSONObject().put("iv", iv).put("ciphertext", ct).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/pair/bootstrap")
                    .header("Authorization", "Bearer $token")
                    .post(postBody)
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val json = JSONObject(resp.body!!.string())
                assertTrue(json.getBoolean("ok"))
                val pcBoot = json.getJSONObject("pc_bootstrap")
                val dec = MeshCrypto.decryptAesGcm(ek, pcBoot.getString("iv"), pcBoot.getString("ciphertext"))
                assertNotNull(dec)
                assertEquals("mesh_host999", dec!!.getString("mesh_id"))
                assertEquals("Test Pad", dec.getString("echo_name"))
            }

            // 3. WS /ws/mesh RFC 6455 upgrade + masked frame exchange
            val wsReq = Request.Builder()
                .url("ws://127.0.0.1:$port/ws/mesh?token=$token")
                .build()
            val ws = client.newWebSocket(wsReq, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"ping_device","msg_id":"m_ws_test"}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    clientReceived.set(text)
                    wsEchoLatch.countDown()
                }
            })
            assertTrue("Timed out awaiting WebSocket echo", wsEchoLatch.await(5, TimeUnit.SECONDS))
            assertTrue(receivedOnServer.get().contains("m_ws_test"))
            assertTrue(clientReceived.get().contains("ack"))
            ws.close(1000, "done")
        } finally {
            server.stop()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun nWayFourDeviceWakeArbitrationIsDeterministic() {
        val phoneLockedLoud = WakeClaim("phone", 0.55f, screenUnlocked = false, userActiveLast30s = false, tsMs = 100L, deviceId = "dev_a_phone")
        val desktopUnlockedQuiet = WakeClaim("desktop", 0.18f, screenUnlocked = true, userActiveLast30s = false, tsMs = 100L, deviceId = "dev_b_desktop")
        val laptopUnlockedLoud = WakeClaim("laptop", 0.34f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L, deviceId = "dev_c_laptop")
        val tabletUnlockedMid = WakeClaim("tablet", 0.25f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L, deviceId = "dev_d_tablet")

        val allFour = listOf(phoneLockedLoud, desktopUnlockedQuiet, laptopUnlockedLoud, tabletUnlockedMid)
        // Unlocked + loudest by > 0.015f wins regardless of ordering
        assertEquals("dev_c_laptop", MeshWakeArbitrator.resolveWinnerMany(allFour))
        assertEquals("dev_c_laptop", MeshWakeArbitrator.resolveWinnerMany(allFour.reversed()))

        // Within 0.015f RMS margin: userActiveLast30s breaks tie
        val tieA = WakeClaim("desktop", 0.30f, screenUnlocked = true, userActiveLast30s = false, tsMs = 100L, deviceId = "dev_1_desk")
        val tieB = WakeClaim("tablet", 0.295f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L, deviceId = "dev_2_tab")
        assertEquals("dev_2_tab", MeshWakeArbitrator.resolveWinnerMany(listOf(tieA, tieB)))

        // Exact tie on all metrics: lexicographically smallest deviceId wins deterministically
        val exact1 = WakeClaim("phone", 0.30f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L, deviceId = "dev_999")
        val exact2 = WakeClaim("tablet", 0.30f, screenUnlocked = true, userActiveLast30s = true, tsMs = 100L, deviceId = "dev_111")
        assertEquals("dev_111", MeshWakeArbitrator.resolveWinnerMany(listOf(exact1, exact2)))
        assertEquals("dev_111", MeshWakeArbitrator.resolveWinnerMany(listOf(exact2, exact1)))
    }

    @Test
    fun dismissEverywhereReminderCrdtSyncCancelsLocalReminders() {
        val now = 2_000_000_000_000L
        val local = listOf(
            JarvisReminder(id = 7L, title = "Take medicine", message = "Time for medicine", triggerAtMs = now + 60_000L, active = true),
            JarvisReminder(id = 8L, title = "Standup", message = "Team sync", triggerAtMs = now + 120_000L, active = true)
        )
        val remoteArr = JSONArray()
            .put(
                JSONObject()
                    .put("sync_uid", "phone_7")
                    .put("title", "Take medicine")
                    .put("trigger_at_ms", now + 60_000L)
                    .put("active", 0)
                    .put("dismissed_at_ms", now)
            )
            .put(
                JSONObject()
                    .put("sync_uid", "win_99")
                    .put("title", "Stretch break")
                    .put("message", "Stand up and stretch")
                    .put("trigger_at_ms", now + 180_000L)
                    .put("active", 1)
                    .put("dismissed_at_ms", 0L)
            )

        val merged = MeshCrdtMerge.mergeReminders(local, remoteArr, nowMs = now)
        assertEquals(listOf(7L), merged.dismissedLocalIds)
        val rem7 = merged.reminders.first { it.id == 7L }
        assertFalse(rem7.active)
        assertEquals(now, rem7.dismissedAtMs)
        assertTrue(merged.reminders.any { it.title == "Standup" && it.active })
        assertTrue(merged.reminders.any { it.title == "Stretch break" && it.active })
    }

    @Test
    fun encryptedConversationTailRoundTripAndPersonaInjection() {
        val secret = MeshCrypto.generateMeshSecret()
        val turns = (1..10).map { i ->
            ConversationTurn(
                role = if (i % 2 == 1) "user" else "assistant",
                text = "Turn number $i",
                tsMs = 1_764_860_000_000L + i * 1_000L,
                deviceName = if (i <= 8) "Desk PC" else "Tablet"
            )
        }

        val encrypted = MeshCrypto.encryptConversationTail(secret, turns, updatedAtMs = 1_764_860_020_000L)
        assertNotNull(encrypted)
        assertEquals(MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID, encrypted!!.configId)

        val decrypted = MeshCrypto.decryptConversationTail(secret, encrypted)
        assertNotNull(decrypted)
        assertEquals(8, decrypted!!.size)
        assertEquals("Turn number 3", decrypted.first().text)
        assertEquals("Turn number 10", decrypted.last().text)
        assertEquals("Tablet", decrypted.last().deviceName)

        // Wrong secret fails cleanly
        assertNull(MeshCrypto.decryptConversationTail(MeshCrypto.generateMeshSecret(), encrypted))

        // Persona injects Recent Cross-Device Conversation Context
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(deviceId = "dev_self", deviceName = "Pocket Phone"),
            telemetryContext = "Battery: 90%",
            memories = emptyList(),
            recentCrossDeviceTurns = decrypted.takeLast(2)
        )
        assertTrue(prompt.contains("## Recent Cross-Device Conversation Context"))
        assertTrue(prompt.contains("[Tablet] User: Turn number 9"))
        assertTrue(prompt.contains("[Tablet] J.A.R.V.I.S.: Turn number 10"))
    }

    @Test
    fun liveClipboardAutoSyncOffByDefaultAndSha256LoopGuarded() {
        assertFalse(JarvisSettings().liveClipboardAutoSync)

        var clockMs = 10_000L
        val guard = MeshClipboardGuard(echoSuppressWindowMs = 10_000L, clock = { clockMs })

        // Strictly OFF when disabled
        assertNull(guard.shouldBroadcastLocalClip("hello world", liveAutoSyncEnabled = false))
        assertFalse(guard.shouldApplyRemoteClip("hello world", MeshClipboardGuard.sha256Hex("hello world"), liveAutoSyncEnabled = false))

        // Privacy Shield blocks sensitive clips and password managers
        assertNull(guard.shouldBroadcastLocalClip("secret-pass", liveAutoSyncEnabled = true, isSensitiveClip = true))
        assertNull(guard.shouldBroadcastLocalClip("otp-1234", liveAutoSyncEnabled = true, foregroundPackage = "com.x8bit.bitwarden"))

        // Valid local clip broadcasts SHA-256 once, duplicate callback blocked
        val hash = guard.shouldBroadcastLocalClip("Meeting notes 42", liveAutoSyncEnabled = true)
        assertNotNull(hash)
        assertEquals(64, hash!!.length)
        assertNull(guard.shouldBroadcastLocalClip("Meeting notes 42", liveAutoSyncEnabled = true))

        // Inbound remote clip applies when opted in, and suppresses immediate local echo!
        val remoteText = "https://example.com/shared"
        val remoteSha = MeshClipboardGuard.sha256Hex(remoteText)
        assertFalse(guard.shouldApplyRemoteClip(remoteText, "bad_hash", liveAutoSyncEnabled = true))
        assertTrue(guard.shouldApplyRemoteClip(remoteText, remoteSha, liveAutoSyncEnabled = true))
        assertNull(guard.shouldBroadcastLocalClip(remoteText, liveAutoSyncEnabled = true))
    }

    @Test
    fun capabilityAutoRoutingAndSeamlessLanBeforeVpnOrdering() {
        val self = MeshDeviceRecord(
            deviceId = "dev_self",
            displayName = "Phone",
            deviceType = "phone",
            platform = "android",
            capabilities = listOf("whatsapp", "sms", "clipboard"),
            online = true,
            isSelf = true
        )
        val winOffline = MeshDeviceRecord(
            deviceId = "dev_win_off",
            displayName = "Old Laptop",
            deviceType = "laptop",
            platform = "windows",
            capabilities = listOf("powershell", "screen_vision"),
            online = false
        )
        val winOnline = MeshDeviceRecord(
            deviceId = "dev_win_on",
            displayName = "Desk PC",
            deviceType = "desktop",
            platform = "windows",
            capabilities = listOf("powershell", "mouse_keyboard_pilot", "screen_vision"),
            online = true
        )
        val ipadOnline = MeshDeviceRecord(
            deviceId = "dev_ipad",
            displayName = "Studio Pad",
            deviceType = "tablet",
            platform = "ipados",
            capabilities = listOf("apple_calendar", "apple_shortcuts"),
            online = true
        )

        val devices = listOf(self, winOffline, winOnline, ipadOnline)
        assertEquals(winOnline, JarvisPcLinkClient.findDeviceWithCapability(devices, "powershell", "dev_self"))
        assertEquals(ipadOnline, JarvisPcLinkClient.findDeviceWithCapability(devices, "apple_calendar", "dev_self"))
        assertEquals(self, JarvisPcLinkClient.findDeviceWithCapability(devices, "whatsapp", "dev_self", includeSelf = true))
        assertNull(JarvisPcLinkClient.findDeviceWithCapability(devices, "ir_blaster", "dev_self"))

        // Seamless LAN + Tailscale Roaming priority: mDNS LAN -> stored LAN -> stored VPN (100.64.0.0/10)
        val ordered = MeshNetworkInfo.prioritizeEndpoints(
            mdnsEndpoints = listOf("http://192.0.2.15:8765"),
            lanUrls = listOf("http://192.0.2.10:8765", "http://192.0.2.15:8765/"),
            vpnUrls = listOf("http://100.64.0.9:8765")
        )
        assertEquals(
            listOf("http://192.0.2.15:8765", "http://192.0.2.10:8765", "http://100.64.0.9:8765"),
            ordered
        )
    }

    @Test
    fun intercomMediaHandoffAndStarkDrop25MbSpecsVerified() {
        val intercomSpec = MeshIntercomAnnounceTool({ JarvisSettings() }, { null }).spec
        assertEquals("mesh_intercom_announce", intercomSpec.name)
        assertEquals(listOf("target_device", "message"), intercomSpec.params.map { it.name })
        assertTrue(intercomSpec.params.all { it.required })

        val handoffSpec = MeshHandoffMediaTool({ JarvisSettings() }, { null }).spec
        assertEquals("mesh_handoff_media", handoffSpec.name)
        assertEquals(listOf("target_device", "url", "pause_local"), handoffSpec.params.map { it.name })
        assertTrue(handoffSpec.params.first().required)
        assertFalse(handoffSpec.params[1].required)

        assertEquals(25 * 1024 * 1024, JarvisPcLinkClient.MAX_BEAM_FILE_BYTES)

        // Persona includes Smart Capability Auto-Routing + Intercom + Media Handoff + Dismiss-Everywhere
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(deviceId = "dev_self", deviceName = "Main Phone"),
            telemetryContext = "Battery: 80%",
            memories = emptyList(),
            pcLinked = true
        )
        assertTrue(prompt.contains("Smart Capability Auto-Routing"))
        assertTrue(prompt.contains("mesh_intercom_announce"))
        assertTrue(prompt.contains("mesh_handoff_media"))
        assertTrue(prompt.contains("dismiss_reminder"))
    }

    @Test
    fun v53UniversalRemoteRpcPayloadFormattingAndParsing() {
        val specs = listOf(
            ToolSpec(
                name = "set_volume",
                description = "Adjust device audio volume.",
                params = listOf(
                    ToolParam("percent", "integer", "Volume percentage", required = true),
                    ToolParam("stream", "string", "Audio stream", required = false)
                ),
                defaultRisk = RiskLevel.SAFE
            ),
            ToolSpec(
                name = "send_sms",
                description = "Send an SMS text message.",
                params = listOf(
                    ToolParam("phone_number", "string", "Recipient", required = true),
                    ToolParam("message", "string", "Body", required = true)
                ),
                defaultRisk = RiskLevel.SENSITIVE
            )
        )

        val allOutcome = JarvisPcLinkClient.formatToolListPayload("Pocket Phone", specs, filter = "")
        assertTrue(allOutcome.success)
        assertTrue(allOutcome.output.contains("Pocket Phone tools (2):"))
        val arr = allOutcome.data!!.getJSONArray("tools")
        assertEquals(2, arr.length())
        assertEquals("set_volume", arr.getJSONObject(0).getString("name"))
        assertEquals("safe", arr.getJSONObject(0).getString("risk"))
        val volParams = arr.getJSONObject(0).getJSONArray("params")
        assertEquals(2, volParams.length())
        assertEquals("percent", volParams.getJSONObject(0).getString("name"))
        assertTrue(volParams.getJSONObject(0).getBoolean("required"))
        assertFalse(volParams.getJSONObject(1).getBoolean("required"))

        // Filter narrows results case-insensitively
        val filtered = JarvisPcLinkClient.formatToolListPayload("Pocket Phone", specs, filter = "SMS")
        assertTrue(filtered.success)
        assertEquals(1, filtered.data!!.getJSONArray("tools").length())
        assertEquals("send_sms", filtered.data!!.getJSONArray("tools").getJSONObject(0).getString("name"))

        // confirm_action parser handles BOTH '<id>:approve'/':deny' AND explicit fields
        assertEquals(
            "cnf_12345678" to true,
            JarvisPcLinkClient.parseConfirmActionPayload(JSONObject().put("value", "cnf_12345678:approve"))
        )
        assertEquals(
            "cnf_12345678" to false,
            JarvisPcLinkClient.parseConfirmActionPayload(JSONObject().put("value", "cnf_12345678:deny"))
        )
        assertEquals(
            "cnf_99887766" to true,
            JarvisPcLinkClient.parseConfirmActionPayload(
                JSONObject().put("confirm_id", "cnf_99887766").put("approved", true)
            )
        )
        assertNull(JarvisPcLinkClient.parseConfirmActionPayload(JSONObject()))

        // invoke_tool argument parser handles both JSONObject and arguments_json string
        val parsedFromObj = JarvisPcLinkClient.parseInvokeToolArguments(
            JSONObject().put("arguments", JSONObject().put("percent", 55))
        )
        assertEquals(55, parsedFromObj.getInt("percent"))
        val parsedFromStr = JarvisPcLinkClient.parseInvokeToolArguments(
            JSONObject().put("arguments_json", """{"app_name":"Spotify"}""")
        )
        assertEquals("Spotify", parsedFromStr.getString("app_name"))
    }

    @Test
    fun v53RemoteControlPolicyQuickExitAndAutoReturn() {
        // EN + DE quick-exit phrases
        assertTrue(RemoteControlPolicy.isQuickExitCommand("Stop controlling my PC"))
        assertTrue(RemoteControlPolicy.isQuickExitCommand("Hey Jarvis, switch back"))
        assertTrue(RemoteControlPolicy.isQuickExitCommand("exit remote"))
        assertTrue(RemoteControlPolicy.isQuickExitCommand("Jarvis, zurück zu diesem Gerät"))
        assertTrue(RemoteControlPolicy.isQuickExitCommand("Fernsteuerung beenden"))
        assertFalse(RemoteControlPolicy.isQuickExitCommand("Open Chrome and search weather"))

        // 10-minute (600_000ms) idle auto-return
        val target = ActiveRemoteTarget("dev_desk", "Desk PC", updatedAtMs = 1_000_000L)
        assertFalse(RemoteControlPolicy.isExpired(target, nowMs = 1_000_000L + 599_999L))
        assertTrue(RemoteControlPolicy.isExpired(target, nowMs = 1_000_000L + 600_000L))
    }

    @Test
    fun v53CallerToolsSpecsSessionLifecycleAndThreeTierPersona() = runTest {
        val remoteToolSpec = MeshRemoteTool({ JarvisSettings() }, { null }).spec
        assertEquals("mesh_remote_tool", remoteToolSpec.name)
        assertEquals(
            listOf("target_device", "tool_name", "arguments_json", "return_preview"),
            remoteToolSpec.params.map { it.name }
        )
        assertTrue(remoteToolSpec.params[0].required)
        assertTrue(remoteToolSpec.params[1].required)
        assertFalse(remoteToolSpec.params[2].required)

        val listSpec = MeshListRemoteToolsTool({ JarvisSettings() }, { null }).spec
        assertEquals("mesh_list_remote_tools", listSpec.name)
        assertEquals(listOf("target_device", "filter"), listSpec.params.map { it.name })
        assertTrue(listSpec.params[0].required)
        assertFalse(listSpec.params[1].required)

        var activeTarget: Pair<String, String>? = null
        val sessionTool = MeshRemoteSessionTool(
            settingsProvider = { JarvisSettings(deviceId = "dev_self", deviceName = "Pocket Phone") },
            meshClientProvider = { null },
            getRemoteTarget = { activeTarget },
            setRemoteTarget = { id, name -> activeTarget = id to name },
            clearRemoteTarget = { activeTarget = null }
        )
        assertEquals("mesh_remote_session", sessionTool.spec.name)
        assertEquals(listOf("start", "stop", "status"), sessionTool.spec.params[0].enumValues)

        val statusLocal = sessionTool.execute(JSONObject().put("action", "status"))
        assertTrue(statusLocal.success)
        assertTrue(statusLocal.message.contains("locally"))

        activeTarget = "dev_desk" to "Desk PC"
        val statusRemote = sessionTool.execute(JSONObject().put("action", "status"))
        assertTrue(statusRemote.success)
        assertTrue(statusRemote.message.contains("Desk PC"))

        val stopOut = sessionTool.execute(JSONObject().put("action", "stop"))
        assertTrue(stopOut.success)
        assertNull(activeTarget)

        // Persona contains 3-tier routing + 2-phase confirmation rule + Active Remote Control Mode block
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(deviceId = "dev_self", deviceName = "Pocket Phone"),
            telemetryContext = "Battery: 91%",
            memories = emptyList(),
            pcLinked = true,
            activeRemoteTarget = "dev_desk" to "Desk PC"
        )
        assertTrue(prompt.contains("mesh_remote_tool"))
        assertTrue(prompt.contains("mesh_list_remote_tools"))
        assertTrue(prompt.contains("mesh_remote_session"))
        assertTrue(prompt.contains("CONFIRMATION_REQUIRED [confirm_id="))
        assertTrue(prompt.contains("## Active Remote Control Mode"))
        assertTrue(prompt.contains("Desk PC"))
    }

    @Test
    fun v531MeshGlobalConfigSyncsIndependentEnglishAndGermanVoices() {
        val secret = MeshCrypto.generateMeshSecret()
        val baseline = JarvisSettings(meshSecret = secret)

        val distinct = baseline.copy(
            languageMode = JarvisLanguageMode.BILINGUAL_EN_DE,
            voiceProfile = JarvisVoiceProfile.ALNILAM,
            voiceProfileEn = JarvisVoiceProfile.ALNILAM,
            voiceProfileDe = JarvisVoiceProfile.FENRIR
        )
        assertTrue(MeshCrypto.hasGlobalConfigDifference(baseline, distinct))
        assertTrue(
            MeshCrypto.hasGlobalConfigDifference(
                distinct,
                distinct.copy(voiceProfileDe = JarvisVoiceProfile.PUCK)
            )
        )
        assertTrue(
            MeshCrypto.hasGlobalConfigDifference(
                distinct,
                distinct.copy(voiceProfileEn = JarvisVoiceProfile.ENCELADUS)
            )
        )

        val encrypted = MeshCrypto.encryptGlobalConfig(distinct, updatedAtMs = 1_790_000_000_000L)
        assertNotNull(encrypted)
        val decrypted = MeshCrypto.decryptAesGcm(secret, encrypted!!.iv, encrypted.ciphertext)
        assertNotNull(decrypted)
        assertEquals("ALNILAM", decrypted!!.getString("voice_profile_en"))
        assertEquals("FENRIR", decrypted.getString("voice_profile_de"))

        val applied = MeshCrypto.applyGlobalConfigPlaintext(baseline, decrypted, encrypted.updatedAtMs)
        assertEquals(JarvisVoiceProfile.ALNILAM, applied.voiceProfile)
        assertEquals(JarvisVoiceProfile.ALNILAM, applied.voiceProfileEn)
        assertEquals(JarvisVoiceProfile.FENRIR, applied.voiceProfileDe)
        assertTrue(applied.hasDistinctBilingualVoices())

        // Backward-compatible legacy peer sending only voice_profile populates both EN & DE
        val legacyPayload = JSONObject().put("voice_profile", "PUCK")
        val appliedLegacy = MeshCrypto.applyGlobalConfigPlaintext(baseline, legacyPayload, 1_790_000_001_000L)
        assertEquals(JarvisVoiceProfile.PUCK, appliedLegacy.voiceProfile)
        assertEquals(JarvisVoiceProfile.PUCK, appliedLegacy.voiceProfileEn)
        assertEquals(JarvisVoiceProfile.PUCK, appliedLegacy.voiceProfileDe)
    }
}
