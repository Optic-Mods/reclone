package io.reclone.engine.install

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pins the on-disk layout of a virtual app.
 *
 * The rules that matter and are easy to break by accident:
 *
 * - private data is per virtual user, while the APK copy is shared;
 * - emulated external storage lives in the host's *external* dir, not in the private root;
 * - the guest's own path is preserved below `virtual/<uid>/`, so the tree on disk is readable;
 * - every spelling of the storage root reaches the same directory;
 * - uninstalling one user never removes another user's install.
 */
class VirtualPackageLayoutTest {

    private lateinit var temp: File
    private lateinit var root: File
    private lateinit var externalRoot: File

    private val pkg = "com.example.app"

    @Before
    fun setUp() {
        temp = Files.createTempDirectory("reclone-layout").toFile()
        root = File(temp, "virtual")
        externalRoot = File(temp, "Android/data/io.reclone")
    }

    @After
    fun tearDown() {
        temp.deleteRecursively()
    }

    private fun layout(userId: Int = 0, emulatedUser: Int = 0) =
        VirtualPackageLayout(root, externalRoot, userId, pkg, emulatedUser)

    @Test
    fun `private tree uses the new names`() {
        val layout = layout()
        assertEquals(File(root, "apps/$pkg"), layout.appDir)
        assertEquals(File(root, "apps/$pkg/base.apk"), layout.apkFile)
        assertEquals(File(root, "apps/$pkg/manifest.conf"), layout.packageConf)
        assertEquals(File(root, "users/0/$pkg"), layout.dataDir)
        assertEquals(File(root, "users_de/0/$pkg"), layout.deDataDir)
    }

    @Test
    fun `external storage keeps the guest path inside the host external dir`() {
        val layout = layout(userId = 2, emulatedUser = 0)

        // virtual/<uid>/storage/emulated/<n>/Android/data/<pkg>
        assertEquals(
            File(externalRoot, "virtual/2/storage/emulated/0/Android/data/$pkg"),
            layout.externalDir
        )
        assertEquals(
            File(externalRoot, "virtual/2/storage/emulated/0/Android/obb/$pkg"),
            layout.externalObbDir
        )
        // Not inside the private root any more: that tree is invisible to the user.
        assertFalse(layout.externalDir.absolutePath.startsWith(root.absolutePath))
    }

    @Test
    fun `emulated user number is part of the path`() {
        val layout = layout(emulatedUser = 10)
        assertEquals(
            File(externalRoot, "virtual/0/storage/emulated/10/Android/data/$pkg"),
            layout.externalDir
        )
    }

    @Test
    fun `every alias resolves to one target per guest path`() {
        val layout = layout(emulatedUser = 0)
        val rules = VirtualPackageLayout.externalRules(
            pkg, 0, layout.externalUserDir, "/storage/emulated/0"
        )
        val dataTargets = rules.filterKeys { it.endsWith("/Android/data/$pkg") }.values.toSet()
        val obbTargets = rules.filterKeys { it.endsWith("/Android/obb/$pkg") }.values.toSet()

        assertEquals("data aliases must share one target", 1, dataTargets.size)
        assertEquals("obb aliases must share one target", 1, obbTargets.size)
        assertEquals(layout.externalDir, dataTargets.first())
        assertEquals(layout.externalObbDir, obbTargets.first())
        // data and obb are separate trees, or an app that ships both clobbers one.
        assertFalse(dataTargets.first() == obbTargets.first())
    }

    @Test
    fun `hardcoded storage aliases are all covered`() {
        val rules = VirtualPackageLayout.externalRules(
            pkg, 10, layout(emulatedUser = 10).externalUserDir, "/storage/emulated/10"
        )
        for (root in listOf(
            "/storage/emulated/10",
            "/storage/emulated/0",
            "/sdcard",
            "/mnt/sdcard",
            "/storage/self/primary"
        )) {
            assertTrue("$root is not mapped", rules.containsKey("$root/Android/data/$pkg"))
        }
    }

    @Test
    fun `the whole storage root is sandboxed, not just Android data`() {
        val layout = layout()
        val rules = VirtualPackageLayout.externalRules(
            pkg, 0, layout.externalUserDir, "/storage/emulated/0"
        )

        for (root in listOf(
            "/storage/emulated/0",
            "/sdcard",
            "/mnt/sdcard",
            "/storage/self/primary",
            "/mnt/user/0/primary",
            "/data/media/0"
        )) {
            assertEquals(
                "$root must resolve into the virtual user's sandbox",
                layout.externalUserDir,
                rules[root]
            )
        }
    }

    @Test
    fun `no guest path resolves outside the sandbox`() {
        val layout = layout(userId = 3, emulatedUser = 10)
        val rules = VirtualPackageLayout.externalRules(
            pkg, 10, layout.externalUserDir, "/storage/emulated/10"
        )

        // This is the invariant of the file sandbox: an app reading /sdcard lands in its own tree.
        val sandbox = layout.externalUserDir.absolutePath
        val escaping = rules.filterValues { !it.absolutePath.startsWith(sandbox) }
        assertTrue("targets outside the sandbox: $escaping", escaping.isEmpty())
    }

    @Test
    fun `uninstalling one user keeps the other user's data and the shared apk`() {
        val user0 = layout(userId = 0)
        val user10 = layout(userId = 10)
        user0.apkFile.parentFile!!.mkdirs()
        user0.apkFile.writeText("apk")
        File(user0.dataDir, "files").mkdirs()
        File(user0.dataDir, "files/keep").writeText("user0")
        File(user10.dataDir, "files").mkdirs()
        File(user10.dataDir, "files/keep").writeText("user10")

        assertTrue(user10.deleteForUser())

        assertFalse("user 10 data must be gone", user10.dataDir.exists())
        assertTrue("user 0 data must survive", File(user0.dataDir, "files/keep").isFile)
        assertTrue("the shared APK must survive", user0.apkFile.isFile)
    }

    @Test
    fun `legacy blackbox tree is migrated into the new layout`() {
        val blackbox = File(temp, "blackbox")
        val legacyApp = File(blackbox, "data/app/$pkg")
        legacyApp.mkdirs()
        File(legacyApp, "base.apk").writeText("apk")
        File(legacyApp, "package.conf").writeText("label=demo")
        val legacyUser = File(blackbox, "data/user/0/$pkg/files")
        legacyUser.mkdirs()
        File(legacyUser, "keep").writeText("data")
        val legacyExternal = File(blackbox, "external/0/$pkg/files")
        legacyExternal.mkdirs()
        File(legacyExternal, "download").writeText("file")

        assertTrue(
            VirtualPackageLayout.migrateFromBlackBoxTree(blackbox, root, externalRoot, 0)
        )

        val layout = layout()
        assertTrue(layout.apkFile.isFile)
        assertTrue(File(layout.dataDir, "files/keep").isFile)
        assertTrue(File(layout.externalDir, "files/download").isFile)
        assertFalse("the old tree must be gone", blackbox.exists())
    }

    @Test
    fun `manifest conf is read from either name`() {
        val layout = layout()
        layout.appDir.mkdirs()
        PackageConf(pkg, "legacy", "1.0", 1L, "$pkg.Main").write(
            File(layout.appDir, "package.conf")
        )

        val conf = layout.readConf()
        assertNotNull(conf)
        assertEquals("legacy", conf!!.label)
    }

    @Test
    fun `root is recovered from an apk path`() {
        val layout = layout(userId = 7)
        assertEquals(root, VirtualPackageLayout.rootOf(layout.apkFile, pkg))
        assertNotNull(VirtualPackageLayout.dataDirFor(layout.apkFile, 7, pkg))
    }
}
