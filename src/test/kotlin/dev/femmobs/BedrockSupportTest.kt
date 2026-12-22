package dev.femmobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Pure-logic and classloading-isolation tests for Geyser/Floodgate Bedrock support (2.5.0). */
class BedrockSupportTest {
    @Test
    fun `normalizeSlider preserves valid bounds and clamps defaults`() {
        assertEquals(SliderSpec(0f, 40f, 1f, 5f), normalizeSlider(0f, 40f, 1f, 5f))
        assertEquals(SliderSpec(5f, 200f, 5f, 200f), normalizeSlider(5f, 200f, 5f, 999f))
        assertEquals(SliderSpec(5f, 200f, 5f, 5f), normalizeSlider(5f, 200f, 5f, -10f))
        assertEquals(SliderSpec(1f, 10f, 1f, 1f), normalizeSlider(1f, 10f, null, null))
    }

    @Test
    fun `normalizeSlider repairs invalid bounds, steps, and non-finite inputs`() {
        assertEquals(SliderSpec(10f, 11f, 1f, 10f), normalizeSlider(10f, 10f, 1f, 10f))
        assertEquals(SliderSpec(10f, 11f, 1f, 10f), normalizeSlider(10f, 5f, 0f, 8f))
        assertEquals(SliderSpec(0f, 2f, 2f, 1f), normalizeSlider(0f, 2f, 5f, 1f))
        assertEquals(SliderSpec(0f, 10f, 1f, 0f), normalizeSlider(Float.NaN, Float.POSITIVE_INFINITY, -2f, Float.NaN))
    }

    @Test
    fun `formatSliderValue omits trailing zero on whole numbers`() {
        assertEquals("5", formatSliderValue(5f))
        assertEquals("0", formatSliderValue(0f))
        assertEquals("2.5", formatSliderValue(2.5f))
    }

    @Test
    fun `formatButtonLabel adds gray subtitle when present`() {
        assertEquals("Random Teleport", formatButtonLabel("Random Teleport", null))
        assertEquals("Random Teleport", formatButtonLabel("Random Teleport", "   "))
        assertEquals("Random Teleport\n§7Somewhere in the wild", formatButtonLabel("Random Teleport", "Somewhere in the wild"))
        assertEquals("Spawn\n§6Quests nearby", formatButtonLabel("Spawn", "§6Quests nearby"))
    }

    @Test
    fun `formatBackends describes every Geyser and Floodgate combination`() {
        assertEquals("Geyser + Floodgate", formatBackends(geyser = true, floodgate = true))
        assertEquals("Geyser", formatBackends(geyser = true, floodgate = false))
        assertEquals("Floodgate", formatBackends(geyser = false, floodgate = true))
        assertEquals("none", formatBackends(geyser = false, floodgate = false))
    }

    @Test
    fun `formatClientDescription formats Java and Bedrock metadata cleanly`() {
        assertEquals("Java", formatClientDescription(null, "WIN32", "KEYBOARD_MOUSE"))
        assertEquals("Bedrock (Geyser, GOOGLE, TOUCH)", formatClientDescription(Bedrock.Backend.GEYSER, "GOOGLE", "TOUCH"))
        assertEquals("Bedrock (Floodgate, UWP)", formatClientDescription(Bedrock.Backend.FLOODGATE, "UWP", "UNKNOWN"))
        assertEquals("Bedrock (Floodgate)", formatClientDescription(Bedrock.Backend.FLOODGATE, "UNKNOWN", null))
    }

    @Test
    fun `formatTextureSkin handles signed, unsigned, and missing textures`() {
        assertEquals("texture:abc123:sig456", NpcFeature.formatTextureSkin("abc123", "sig456"))
        assertEquals("texture:abc123", NpcFeature.formatTextureSkin("abc123", null))
        assertEquals("texture:abc123", NpcFeature.formatTextureSkin("abc123", "  "))
        assertNull(NpcFeature.formatTextureSkin(null, "sig456"))
        assertNull(NpcFeature.formatTextureSkin("   ", "sig456"))
    }

    @Test
    fun `Bedrock entry point loads without Geyser or Floodgate classes on the classpath`() {
        // org.geysermc.* is compileOnly and absent from the test runtime classpath; inspecting Bedrock's
        // public signatures verifies no Geyser/Floodgate/Cumulus type leaks into it.
        val methods = Bedrock::class.java.declaredMethods
        for (method in methods) {
            assertFalse(method.returnType.name.startsWith("org.geysermc."), "Unexpected Geyser return type on ${method.name}")
            for (param in method.parameterTypes) {
                assertFalse(param.name.startsWith("org.geysermc."), "Unexpected Geyser parameter type on ${method.name}")
            }
        }
    }

    @Test
    fun `ViaSupport loads without ViaVersion classes on the classpath and evaluates protocol thresholds`() {
        for (method in ViaSupport::class.java.declaredMethods) {
            assertFalse(method.returnType.name.startsWith("com.viaversion."), "Unexpected ViaVersion return type on ${method.name}")
            for (param in method.parameterTypes) {
                assertFalse(param.name.startsWith("com.viaversion."), "Unexpected ViaVersion parameter type on ${method.name}")
            }
        }
        // Unknown / native protocol assumes current server support.
        kotlin.test.assertTrue(ViaSupport.supportsHexColors(-1))
        kotlin.test.assertTrue(ViaSupport.supportsItemModel(-1))
        kotlin.test.assertTrue(ViaSupport.supportsDialogs(-1))
        kotlin.test.assertTrue(ViaSupport.supportsMannequin(-1))

        // Pre-1.16 (578 = 1.15.2) lacks hex colors, item_model, dialogs, mannequin.
        assertFalse(ViaSupport.supportsHexColors(578))
        assertFalse(ViaSupport.supportsItemModel(578))
        assertFalse(ViaSupport.supportsDialogs(578))

        // 1.21.4 (769) / 1.21.5 (770) have hex + item_model, but not 1.21.6+ Dialogs (771).
        kotlin.test.assertTrue(ViaSupport.supportsHexColors(769))
        kotlin.test.assertTrue(ViaSupport.supportsItemModel(769))
        assertFalse(ViaSupport.supportsDialogs(769))
        assertFalse(ViaSupport.supportsDialogs(770))

        // 1.21.6 (771) supports Dialogs; 1.21.9+ (773) supports Mannequin.
        kotlin.test.assertTrue(ViaSupport.supportsDialogs(771))
        assertFalse(ViaSupport.supportsMannequin(771))
        kotlin.test.assertTrue(ViaSupport.supportsMannequin(773))

        assertEquals("none", formatViaSummary(installed = false, version = "5.13.2"))
        assertEquals("ViaVersion 5.13.2", formatViaSummary(installed = true, version = "5.13.2"))
        assertEquals("ViaVersion", formatViaSummary(installed = true, version = null))
        assertEquals("Java", formatJavaClientDescription(-1, null))
        assertEquals("Java (1.21.4 / protocol 769)", formatJavaClientDescription(769, "1.21.4"))
        assertEquals("Java (protocol 767)", formatJavaClientDescription(767, null))
    }
}
