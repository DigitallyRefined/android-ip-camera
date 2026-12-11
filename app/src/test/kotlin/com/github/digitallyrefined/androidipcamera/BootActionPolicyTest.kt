package com.github.digitallyrefined.androidipcamera

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootActionPolicyTest {
    @Test
    fun `only the protected system boot action is accepted`() {
        assertTrue(BootReceiver.isSupportedBootAction(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(BootReceiver.isSupportedBootAction("android.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootReceiver.isSupportedBootAction(null))
    }
}
