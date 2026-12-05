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
 * Pins the on-disk layout to BlackBox's `BEnvironment`.
 *
 * These are the paths a guest app's own code reasons about (`getFilesDir().getParentFile()`,
 * `ApplicationInfo.dataDir`, hard-coded `/data/user/0/<pkg>`), so a silent change here is a
 * runtime failure on a device that no unit test would otherwise catch.
 */
class VirtualPackageLayoutTest {

    private lateinit var temp: File
    private lateinit var root: File

    @Before
    fun setUp() {
        temp = Files.createTempDirectory("reclone-layout").toFile()
        root = File(temp, "blackbox")
    }

    @After
    fun tearDown() {
        temp.deleteRecursively()
    }

    @Test
    fun rootIsTheParentOfTheCacheDir() {
        val cacheDir = File(temp, "cache")
        assertEquals(File(temp, "blackbox"), VirtualPackageLayout.rootFor(cacheDir))
    }

    @Test
    fun appAndUserDirectoriesMirrorBlackBox() {
        val layout = VirtualPackageLayout(root, userId = 0, packageName = "com.example.app")

        assertEquals(
            File(root, "data/app/com.example.app/base.apk"),
            layout.apkFile
        )
        assertEquals(File(root, "data/app/com.example.app/lib"), layout.libDir)
        assertEquals(File(root, "data/app/com.example.app/split"), layout.splitsDir)
        assertEquals(File(root, "data/app/com.example.app/package.conf"), layout.packageConf)
        assertEquals(File(root, "data/user/0/com.example.app"), layout.dataDir)
        assertEquals(File(root, "data/user/0/com.example.app/files"), layout.filesDir)
        assertEquals(File(root, "data/user/0/com.example.app/cache"), layout.cacheDir)
        assertEquals(File(root, "data/user/0/com.example.app/databases"), layout.databasesDir)
        assertEquals(File(root, "data/user_de/0/com.example.app"), layout.deDataDir)
        assertEquals(File(root, "external/0/com.example.app"), layout.externalDir)
    }

    @Test
    fun userDataIsPerUserWhileTheAppIsShared() {
        val first = VirtualPackageLayout(root, userId = 0, packageName = "com.example.app")
        val second = VirtualPackageLayout(root, userId = 10, packageName = "com.example.app")

        assertEquals(first.apkFile, second.apkFile)
        assertEquals(first.libDir, second.libDir)
        assertFalse(first.dataDir == second.dataDir)
    }

    @Test
    fun splitFilesAreOrderedAndNamed() {
        val layout = VirtualPackageLayout(root, userId = 0, packageName = "com.example.app")
        layout.directories().forEach { it.mkdirs() }
        File(layout.splitsDir, "config.xxhdpi.apk").writeText("x")
        File(layout.splitsDir, "config.arm64_v8a.apk").writeText("x")
        // Not an APK: must not appear in the dex path or the split name list.
        File(layout.splitsDir, "notes.txt").writeText("x")

        assertEquals(
            listOf("config.arm64_v8a", "config.xxhdpi"),
            layout.splitNames()
        )
        assertEquals(
            File(layout.splitsDir, "config.arm64_v8a.apk"),
            layout.splitFile("config.arm64_v8a")
        )
    }

    @Test
    fun splitNamesAreValidatedBecauseTheyBecomeFileNames() {
        assertTrue(VirtualPackageLayout.isSafeSplitName("config.arm64_v8a"))
        assertFalse(VirtualPackageLayout.isSafeSplitName(".."))
        assertFalse(VirtualPackageLayout.isSafeSplitName("../escape"))
        assertFalse(VirtualPackageLayout.isSafeSplitName("a/b"))
        assertFalse(VirtualPackageLayout.isSafeSplitName(""))
    }

    @Test
    fun packageConfRoundTripsThroughDisk() {
        val layout = VirtualPackageLayout(root, userId = 0, packageName = "com.example.app")
        layout.directories().forEach { it.mkdirs() }
        val conf = PackageConf(
            packageName = "com.example.app",
            label = "Example & Co",
            versionName = "1.2.3",
            versionCode = 42L,
            mainActivity = "com.example.app.Main",
            splitNames = listOf("config.arm64_v8a", "config.xxhdpi"),
            installedAt = 1234L
        )

        assertTrue(layout.writeConf(conf))
        assertEquals(conf, layout.readConf())
    }

    @Test
    fun packageConfIgnoresUnknownKeys() {
        val parsed = PackageConf.parse(
            """
            # written by a newer build
            packageName=com.example.app
            label=Example
            versionName=1.0
            versionCode=7
            mainActivity=com.example.app.Main
            splitNames=config.arm64_v8a
            futureKey=whatever
            """.trimIndent()
        )

        assertNotNull(parsed)
        assertEquals("com.example.app", parsed!!.packageName)
        assertEquals(listOf("config.arm64_v8a"), parsed.splitNames)
        assertEquals(7L, parsed.versionCode)
    }

    @Test
    fun migrateFromMovesTheOldInstallTree() {
        val userId = 0
        val packageName = "com.example.app"
        val legacy = File(File(temp, "files/engine-files/engine-virtual/$userId"), packageName)
        File(legacy, "data").mkdirs()
        File(legacy, "lib").mkdirs()
        File(legacy, "base.apk").writeText("apk")
        File(legacy, "data/settings.db").writeText("db")
        File(legacy, "lib/libfoo.so").writeText("so")

        val layout = VirtualPackageLayout(root, userId, packageName)
        assertTrue(layout.migrateFrom(legacy))

        assertTrue(layout.isInstalled())
        assertTrue(File(layout.filesDir, "settings.db").isFile)
        assertTrue(File(layout.libDir, "libfoo.so").isFile)
        assertFalse(legacy.exists())
    }

    @Test
    fun dataDirIsDerivedFromTheStoredApkPath() {
        val expected = VirtualPackageLayout(root, userId = 3, packageName = "com.example.app")
        val apk = expected.apkFile

        assertEquals(expected.dataDir, VirtualPackageLayout.dataDirFor(apk, 3, "com.example.app"))
        assertEquals(expected.deDataDir, VirtualPackageLayout.deDataDirFor(apk, 3, "com.example.app"))
        assertEquals(
            expected.externalDir,
            VirtualPackageLayout.externalDirFor(apk, 3, "com.example.app")
        )
    }
}
