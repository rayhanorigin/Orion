package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupTest {

    private val wrapper = Option("dxwrapper")
    private val vkd3d = Option("dxwrapperConfig", "vkd3dVersion", "None")
    private val dxvk = Option("dxwrapperConfig", "version")
    private val present = Option("graphicsDriverConfig", "presentMode", "mailbox")
    private val stretch = Option("fullscreenStretched", fallback = "0")

    private val container = mapOf(
        "dxwrapper" to "dxml",
        "dxwrapperConfig" to "version=1.10.3,vkd3dVersion=None,dxmlHud=1",
        "graphicsDriverConfig" to "version=System;presentMode=mailbox;passthrough=1",
        "fullscreenStretched" to "0",
        "envVars" to "A=1 B=2",
    )

    private fun game() = Setup(1, "g", "Game", container + ("envVars" to ""), container + ("envVars" to ""), true, "A=1 B=2")

    @Test
    fun partsKeepOrderAndNeverBreakTheList() {
        assertEquals("a=1;b=3;c=4", Parts.put("graphicsDriverConfig", "a=1;b=2;c=4", "b", "3"))
        assertEquals("a=1,c=4", Parts.put("dxwrapperConfig", "a=1,b=2,c=4", "b", null))
        assertEquals("a=1 b=xy", Parts.put("envVars", "a=1", "b", "x y"))
        assertEquals("k=v=w", Parts.write("envVars", Parts.read("envVars", "k=v=w")))
    }

    @Test
    fun aGameStoresOnlyWhatDiffersAndGoesBackToItsContainer() {
        val (changed, stored) = game().with(present, "fifo")
        assertTrue(changed.overridden(present))
        assertTrue(stored.getValue("graphicsDriverConfig")!!.contains("presentMode=fifo"))
        val (back, cleared) = changed.reset(present)
        assertFalse(back.overridden(present))
        assertNull(cleared.getValue("graphicsDriverConfig"))
    }

    @Test
    fun aContainerStoresEveryChange() {
        val setup = Setup(1, null, "Box", container, null, true)
        val (changed, stored) = setup.with(stretch, "1")
        assertEquals("1", changed[stretch])
        assertEquals(mapOf<String, String?>("fullscreenStretched" to "1"), stored)
        assertFalse(changed.overridden(stretch))
    }

    @Test
    fun leavingDxmlTurnsPassThroughOffAndReturningRestoresIt() {
        val (other, stored) = game().with(wrapper, "dxvk+vkd3d")
        assertEquals("0", Parts.read("graphicsDriverConfig", stored.getValue("graphicsDriverConfig")!!)["passthrough"])
        val (back, cleared) = other.with(wrapper, "dxml")
        assertEquals("1", Parts.read("graphicsDriverConfig", back.values.getValue("graphicsDriverConfig"))["passthrough"])
        assertNull(cleared.getValue("dxwrapper"))
        assertNull(cleared.getValue("graphicsDriverConfig"))
    }

    @Test
    fun vkd3dLiftsAnOldDxvkAndDxmlDropsVkd3d() {
        val (dx, _) = game().with(wrapper, "dxvk+vkd3d")
        val (with12, _) = dx.with(vkd3d, "2.14.1")
        assertEquals(Setup.DXVK_FOR_VKD3D, with12[dxvk])
        val (dxml, _) = with12.with(wrapper, "dxml")
        assertEquals("None", dxml[vkd3d])
    }

    @Test
    fun resettingAnEntryTheContainerNeverStoredLeavesNothingBehind() {
        val limit = Option("dxwrapperConfig", "dxmlFrameLimit", "off")
        val (limited, _) = game().with(limit, "30")
        val (_, cleared) = limited.reset(limit)
        assertNull(cleared.getValue("dxwrapperConfig"))
    }

    @Test
    fun majorReadsVersionNames() {
        assertEquals(1, Setup.major("1.10.3-async"))
        assertEquals(2, Setup.major("dxvk-2.3.1-arm64ec"))
        assertNull(Setup.major("None"))
    }

    @Test
    fun defaultWrapperIsDxvkAndVkd3dOnAllDevices() {
        assertEquals("dxvk+vkd3d", com.orion.emu.container.Container.DEFAULT_DXWRAPPER)
        assertEquals("2.14.1", com.orion.emu.core.DefaultVersion.VKD3D)
        assertTrue(com.orion.emu.container.Container.DEFAULT_DXWRAPPERCONFIG.contains("vkd3dVersion=2.14.1"))
    }

    @Test
    fun switchingFromDxmlToDxvkEnablesDefaultVkd3dWhileKeepingManualOff() {
        val (dx, _) = game().with(wrapper, "dxvk+vkd3d")
        assertEquals("2.14.1", dx[vkd3d])
        val (manualOff, _) = dx.with(vkd3d, "None")
        assertEquals("None", manualOff[vkd3d])
    }
}
