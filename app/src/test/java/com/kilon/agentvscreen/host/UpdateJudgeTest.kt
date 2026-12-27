package com.kilon.agentvscreen.host

import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.tr
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class UpdateJudgeTest {
    private fun pkg(name: String = "com.kilon.agentvscreen", code: Long = 119, signer: String? = "aa") = PackageInfo().apply {
        packageName = name; longVersionCode = code
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(listOfNotNull(signer).map(::Signature).toTypedArray()) }
    }

    @Test fun onlyThisAppByItsOwnSignerAndNotAnOlderOneIsInstalled() {
        val ours = pkg()
        assertEquals(null, UpdateFile.judge(pkg(code = 120), ours))
        assertEquals("the same code may replace itself", null, UpdateFile.judge(pkg(), ours))
        for (bad in listOf(null, pkg(name = "com.other"), pkg(code = 118))) assertEquals(tr(S.update_bad_file), UpdateFile.judge(bad, ours))
        for (other in listOf(pkg(code = 120, signer = "bb"), pkg(code = 120, signer = null))) assertEquals(tr(S.update_other_signer), UpdateFile.judge(other, ours))
    }
}
