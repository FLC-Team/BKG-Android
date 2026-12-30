package cn.flc.bk

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Inspect the installed APK and provider without granting a URI or opening system settings. */
@RunWith(AndroidJUnit4::class)
class UpdateApkDeviceTest {
    /** Optional signed release staged in the test app's cache. Never installs or opens it. */
    @Test fun releaseArchiveUsesItsOwnManifestAndPinnedSigner() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("signedUpdateApk") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(app.cacheDir, "signed-update-fixture.apk")
        val release = app.packageManager.updatePackage(file)
        assertFalse(release.debug)
        assertEquals(app.packageName, release.name)
        release.requireReleaseBuild()
        release.requireUpgrade(release.copy(code = release.code - 1), checkNotNull(release.version))
    }

    @Test fun archiveAndInstalledSignerMatchAndDevelopmentBuildsCannotSelfUpdate() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = app.packageManager.updatePackage()
        assertEquals(app.packageName, installed.name)
        assertEquals(64, installed.signer?.length)
        assertEquals(installed, app.packageManager.updatePackage(File(app.applicationInfo.sourceDir)))
        if (installed.debug) {
            assertThrows(IOException::class.java) { installed.requireReleaseBuild() }
        }
    }

    @Test fun onlyVerifiedSubdirectoryCanReceiveAnInstallerUri() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val authority = "${app.packageName}.updates"
        val provider = checkNotNull(app.packageManager.resolveContentProvider(authority, 0))
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        fun uri(path: String) = FileProvider.getUriForFile(app, authority, File(app.cacheDir, path))
        assertEquals("content", uri("updates/verified/${"a".repeat(64)}.apk").scheme)
        for (path in listOf("updates/fetch-123.apk", "updates/verified/../fetch-456.apk", "cover.png")) {
            assertThrows(IllegalArgumentException::class.java) { uri(path) }
        }
    }
}
