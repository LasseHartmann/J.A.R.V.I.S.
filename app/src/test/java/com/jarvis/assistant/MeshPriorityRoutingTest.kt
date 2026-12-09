package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.link.MeshTargetResolver
import com.jarvis.assistant.tools.MeshListDevicesTool
import com.jarvis.assistant.tools.MeshSetPriorityDeviceTool
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshPriorityRoutingTest {

    private fun sampleMesh(): List<MeshDeviceRecord> = listOf(
        MeshDeviceRecord(
            deviceId = "dev_xiaomi_15",
            displayName = "Xiaomi 15",
            deviceType = "phone",
            platform = "android",
            online = true,
            isSelf = true,
            lastSeenMs = 1_000L
        ),
        MeshDeviceRecord(
            deviceId = "dev_pixel_9",
            displayName = "Work Phone",
            deviceType = "phone",
            platform = "android",
            online = true,
            isSelf = false,
            lastSeenMs = 9_999L // fresher heartbeat than priority phone!
        ),
        MeshDeviceRecord(
            deviceId = "dev_backup_phone",
            displayName = "Backup Phone",
            deviceType = "phone",
            platform = "ios",
            online = false,
            isSelf = false,
            lastSeenMs = 500L
        ),
        MeshDeviceRecord(
            deviceId = "dev_studio_pc",
            displayName = "Studio PC",
            deviceType = "desktop",
            platform = "windows",
            online = true,
            lastSeenMs = 2_000L
        ),
        MeshDeviceRecord(
            deviceId = "dev_laptop",
            displayName = "Travel Laptop",
            deviceType = "laptop",
            platform = "windows",
            online = true,
            lastSeenMs = 8_000L
        ),
        MeshDeviceRecord(
            deviceId = "dev_ipad_pro",
            displayName = "iPad Pro",
            deviceType = "tablet",
            platform = "ipados",
            online = true,
            lastSeenMs = 4_000L
        ),
        MeshDeviceRecord(
            deviceId = "dev_tab_s9",
            displayName = "Galaxy Tab",
            deviceType = "tablet",
            platform = "android",
            online = true,
            lastSeenMs = 9_000L
        )
    )

    @Test
    fun priorityPhoneWinsOverFresherHeartbeatPhoneAndRespectsModifiers() {
        val devices = sampleMesh()
        val priority = mapOf("phone" to "dev_xiaomi_15", "desktop" to "dev_studio_pc", "tablet" to "dev_ipad_pro")

        for (selector in listOf("phone", "my phone", "the phone", "handy", "mein handy", "haupthandy", "priority phone", "primary phone")) {
            val res = MeshTargetResolver.resolveWithMeta(selector, "dev_studio_pc", devices, priority)
            assertEquals("Selector '$selector' should pick priority phone", listOf("dev_xiaomi_15"), res.targets.map { it.deviceId })
            assertNull(res.fallbackFromPriorityName)
            assertNull(res.offlinePriorityName)
        }

        // Priority desktop beats fresher Windows laptop for "pc" / "computer" / "my pc"
        for (selector in listOf("pc", "my pc", "computer", "mein pc", "hauptpc", "windows")) {
            val res = MeshTargetResolver.resolveWithMeta(selector, "dev_xiaomi_15", devices, priority)
            assertEquals("Selector '$selector' should pick priority desktop", listOf("dev_studio_pc"), res.targets.map { it.deviceId })
        }

        // If no desktop priority is set, laptop priority wins for "pc"
        val laptopPriority = mapOf("laptop" to "dev_laptop")
        val pcFromLaptop = MeshTargetResolver.resolve("pc", "dev_xiaomi_15", devices, laptopPriority)
        assertEquals(listOf("dev_laptop"), pcFromLaptop.map { it.deviceId })

        // Priority tablet beats fresher tablet
        val tabRes = MeshTargetResolver.resolve("my tablet", "dev_xiaomi_15", devices, priority)
        assertEquals(listOf("dev_ipad_pro"), tabRes.map { it.deviceId })
    }

    @Test
    fun explicitDeviceIdAndDisplayNameAlwaysBeatPriority() {
        val devices = sampleMesh()
        val priority = mapOf("phone" to "dev_xiaomi_15")

        val byName = MeshTargetResolver.resolve("Work Phone", "dev_xiaomi_15", devices, priority)
        assertEquals(listOf("dev_pixel_9"), byName.map { it.deviceId })

        val byId = MeshTargetResolver.resolve("dev_backup_phone", "dev_xiaomi_15", devices, priority)
        assertEquals(listOf("dev_backup_phone"), byId.map { it.deviceId })

        // "other phone" excludes self even when self is priority phone
        val otherPhone = MeshTargetResolver.resolve("other phone", "dev_xiaomi_15", devices, priority)
        assertEquals(listOf("dev_pixel_9"), otherPhone.map { it.deviceId })
    }

    @Test
    fun pluralCategoryBroadcastSelectorsReturnAllMatchingDevices() {
        val devices = sampleMesh()
        val priority = mapOf("phone" to "dev_xiaomi_15", "tablet" to "dev_ipad_pro")

        // 2 online phones + 1 offline phone -> returns both online phones, priority first
        for (selector in listOf("all phones", "phones", "every phone", "alle handys", "handys")) {
            val res = MeshTargetResolver.resolve(selector, "dev_studio_pc", devices, priority)
            assertEquals("Selector '$selector' should fan out to online phones", listOf("dev_xiaomi_15", "dev_pixel_9"), res.map { it.deviceId })
        }

        // All tablets -> both online tablets, priority first
        val allTabs = MeshTargetResolver.resolve("all tablets", "dev_studio_pc", devices, priority)
        assertEquals(listOf("dev_ipad_pro", "dev_tab_s9"), allTabs.map { it.deviceId })

        // All PCs -> desktop + laptop
        val allPcs = MeshTargetResolver.resolve("all pcs", "dev_xiaomi_15", devices, priority)
        assertEquals(setOf("dev_studio_pc", "dev_laptop"), allPcs.map { it.deviceId }.toSet())

        // If ALL phones are offline, plural broadcast falls back to returning all offline phones
        val allOfflinePhones = devices.map { if (it.deviceType == "phone") it.copy(online = false) else it }
        val offlineBroadcast = MeshTargetResolver.resolve("all phones", "dev_studio_pc", allOfflinePhones, priority)
        assertEquals(3, offlineBroadcast.size)
        assertEquals("dev_xiaomi_15", offlineBroadcast.first().deviceId)
    }

    @Test
    fun offlinePriorityDeviceFallsBackWithTransparentNoticeOrReportsOfflinePriority() {
        val devices = sampleMesh().map {
            if (it.deviceId == "dev_xiaomi_15") it.copy(online = false, isSelf = false) else it
        }
        val priority = mapOf("phone" to "dev_xiaomi_15")

        // Priority phone offline, Work Phone online -> routes to Work Phone with fallbackFromPriorityName
        val fallback = MeshTargetResolver.resolveWithMeta("my phone", "dev_studio_pc", devices, priority)
        assertEquals(listOf("dev_pixel_9"), fallback.targets.map { it.deviceId })
        assertEquals("Xiaomi 15", fallback.fallbackFromPriorityName)
        assertNull(fallback.offlinePriorityName)

        // All phones offline -> returns offline priority phone with offlinePriorityName
        val noneOnline = devices.map { if (it.deviceType == "phone") it.copy(online = false) else it }
        val offlineRes = MeshTargetResolver.resolveWithMeta("phone", "dev_studio_pc", noneOnline, priority)
        assertEquals(listOf("dev_xiaomi_15"), offlineRes.targets.map { it.deviceId })
        assertNull(offlineRes.fallbackFromPriorityName)
        assertEquals("Xiaomi 15", offlineRes.offlinePriorityName)
    }

    @Test
    fun revokeAndRetypePruneAndMigratePriorityDevicesCleanly() {
        val initial = mapOf(
            "phone" to "dev_xiaomi_15",
            "desktop" to "dev_studio_pc"
        )

        // Revoking priority phone clears phone slot, preserves desktop
        val afterRevoke = MeshCrypto.prunePriorityDevicesForDevice(initial, "dev_xiaomi_15", revoked = true)
        assertFalse(afterRevoke.containsKey("phone"))
        assertEquals("dev_studio_pc", afterRevoke["desktop"])

        // Retyping priority phone -> tablet migrates priority to unoccupied tablet slot
        val afterRetypeOpen = MeshCrypto.prunePriorityDevicesForDevice(initial, "dev_xiaomi_15", newDeviceType = "tablet", revoked = false)
        assertFalse(afterRetypeOpen.containsKey("phone"))
        assertEquals("dev_xiaomi_15", afterRetypeOpen["tablet"])
        assertEquals("dev_studio_pc", afterRetypeOpen["desktop"])

        // Retyping priority phone -> desktop when desktop ALREADY has a priority does NOT clobber desktop
        val afterRetypeOccupied = MeshCrypto.prunePriorityDevicesForDevice(initial, "dev_xiaomi_15", newDeviceType = "desktop", revoked = false)
        assertFalse(afterRetypeOccupied.containsKey("phone"))
        assertEquals("dev_studio_pc", afterRetypeOccupied["desktop"])
    }

    @Test
    fun meshCryptoGlobalConfigRoundTripsPriorityDevicesEmptyClearAndV68Compat() {
        val secret = MeshCrypto.generateMeshSecret()
        val withPriority = JarvisSettings(
            meshSecret = secret,
            priorityDevices = mapOf("PHONE" to "dev_xiaomi_15", "desktop" to "dev_studio_pc", "" to "ignored", "tablet" to "  ")
        )
        assertTrue(MeshCrypto.hasGlobalConfigDifference(JarvisSettings(meshSecret = secret), withPriority))

        // 1. Encrypt & decrypt round-trip preserves normalized priority_devices
        val enc = MeshCrypto.encryptGlobalConfig(withPriority, updatedAtMs = 1_800_000_000_000L)
        assertNotNull(enc)
        val dec = MeshCrypto.decryptAesGcm(secret, enc!!.iv, enc.ciphertext)
        assertNotNull(dec)
        assertTrue(dec!!.has("priority_devices"))

        val applied = MeshCrypto.applyGlobalConfigPlaintext(JarvisSettings(meshSecret = secret), dec, enc.updatedAtMs)
        assertEquals(mapOf("phone" to "dev_xiaomi_15", "desktop" to "dev_studio_pc"), applied.priorityDevices)

        // 2. Empty priority_devices ({}) explicitly clears synced priority across peers!
        val cleared = withPriority.copy(priorityDevices = emptyMap())
        val encCleared = MeshCrypto.encryptGlobalConfig(cleared, updatedAtMs = 1_800_000_005_000L)!!
        val decCleared = MeshCrypto.decryptAesGcm(secret, encCleared.iv, encCleared.ciphertext)!!
        assertTrue(decCleared.has("priority_devices"))
        assertEquals(0, decCleared.getJSONObject("priority_devices").length())

        val afterClear = MeshCrypto.applyGlobalConfigPlaintext(applied, decCleared, encCleared.updatedAtMs)
        assertTrue(afterClear.priorityDevices.isEmpty())

        // 3. Older v6.8.x peer payload WITHOUT "priority_devices" key preserves current.priorityDevices
        val legacyV68Plain = JSONObject().put("user_title", "Commander")
        val afterLegacy = MeshCrypto.applyGlobalConfigPlaintext(applied, legacyV68Plain, 1_800_000_010_000L)
        assertEquals("Commander", afterLegacy.userTitle)
        assertEquals(applied.priorityDevices, afterLegacy.priorityDevices)
    }

    @Test
    fun meshToolsPersonaAndContextRouterSupportPriorityDevices() = runTest {
        var settings = JarvisSettings(
            deviceId = "dev_xiaomi_15",
            deviceName = "Xiaomi 15",
            deviceType = "phone",
            priorityDevices = mapOf("phone" to "dev_xiaomi_15", "desktop" to "dev_studio_pc")
        )

        // MeshListDevicesTool tags [PRIORITY PHONE] & is_priority=true
        val listTool = MeshListDevicesTool(settingsProvider = { settings }, meshClientProvider = { null })
        val listOut = listTool.execute(JSONObject())
        assertTrue(listOut.success)
        assertTrue(listOut.message.contains("[PRIORITY PHONE]"))
        assertTrue(listOut.data!!.getJSONArray("devices").getJSONObject(0).getBoolean("is_priority"))

        // MeshSetPriorityDeviceTool handles status, set, clear
        var lastCall: Triple<String?, String?, Boolean>? = null
        val setTool = MeshSetPriorityDeviceTool(
            settingsProvider = { settings },
            meshClientProvider = { null },
            setPriorityOverride = { devId, cat, enabled ->
                lastCall = Triple(devId, cat, enabled)
                if (enabled) {
                    settings = settings.copy(priorityDevices = settings.priorityDevices + ((cat ?: "phone") to devId.orEmpty()))
                    true to "Set priority"
                } else {
                    settings = settings.copy(priorityDevices = emptyMap())
                    true to "Cleared priority"
                }
            }
        )
        val statusOut = setTool.execute(JSONObject().put("action", "status"))
        assertTrue(statusOut.success)
        assertTrue(statusOut.message.contains("Priority Phone"))
        assertTrue(statusOut.message.contains("Priority Desktop"))

        val setOut = setTool.execute(
            JSONObject().put("action", "set").put("target_device", "dev_pixel_9").put("category", "phone")
        )
        assertTrue(setOut.success)
        assertEquals(Triple("dev_pixel_9", "phone", true), lastCall)

        val clearOut = setTool.execute(JSONObject().put("action", "clear").put("category", "phone"))
        assertTrue(clearOut.success)
        assertEquals(Triple(null, "phone", false), lastCall)

        // Persona tags self & connected peer with [PRIORITY ...] and mentions mesh_set_priority_device
        val personaPrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(
                deviceId = "dev_xiaomi_15",
                deviceName = "Xiaomi 15",
                deviceType = "phone",
                priorityDevices = mapOf("phone" to "dev_xiaomi_15", "desktop" to "dev_studio_pc")
            ),
            telemetryContext = "Battery: 85%",
            memories = emptyList(),
            meshDevices = sampleMesh()
        )
        assertTrue(personaPrompt.contains("Xiaomi 15 [PRIORITY PHONE]"))
        assertTrue(personaPrompt.contains("Studio PC [desktop / windows] — ONLINE [PRIORITY DESKTOP]"))
        assertTrue(personaPrompt.contains("mesh_set_priority_device"))

        // ToolContextRouter routes priority keywords to ToolDomain.MESH with zero idle overhead
        assertTrue(ToolDomain.MESH in ToolContextRouter.detectDomains("Make Xiaomi my priority phone"))
        assertTrue(ToolDomain.MESH in ToolContextRouter.detectDomains("Set Studio PC as my default pc"))
        assertTrue(ToolDomain.MESH in ToolContextRouter.detectDomains("Welches Handy ist mein Haupthandy?"))
        assertTrue("mesh_set_priority_device" in ToolContextRouter.DOMAIN_TOOLS[ToolDomain.MESH].orEmpty())
        assertFalse(ToolDomain.MESH in ToolContextRouter.detectDomains("What is the weather in Berlin?"))
    }
}
