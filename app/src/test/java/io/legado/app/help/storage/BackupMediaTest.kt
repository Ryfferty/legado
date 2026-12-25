package io.legado.app.help.storage

import com.google.gson.JsonParser
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BackupMediaTest {

    @Test
    fun restoreMediaSpaceCountsCurrentAndIncomingSelectedDirectories() =
        withTempDirectory { root ->
            val backupRoot = root.resolve("backup").apply { mkdirs() }
            val externalRoot = root.resolve("external").apply { mkdirs() }
            backupRoot.resolve("covers/incoming.cover").apply {
                parentFile?.mkdirs()
                writeText("1234")
            }
            externalRoot.resolve("covers/current.cover").apply {
                parentFile?.mkdirs()
                writeText("123456")
            }
            externalRoot.resolve("bg/current.png").apply {
                parentFile?.mkdirs()
                writeText("ignored")
            }

            assertEquals(
                10L,
                requiredRestoreMediaBytes(backupRoot, externalRoot, listOf("covers", "bg")),
            )
        }

    @Test
    fun selectedBackupFilesFollowContentGroups() {
        assertEquals(
            listOf(
                "bookshelf.json",
                "bookGroup.json",
                "bookMemo.json",
                "readRecord.json",
                "searchHistory.json",
            ),
            selectedBackupFileNames {
                it == "backupBookshelf" || it == "backupHistory"
            },
        )

        val allFiles = selectedBackupFileNames { true }
        assertEquals(
            listOf(
                "bookshelf.json",
                "bookGroup.json",
                "bookMemo.json",
                "bookmark.json",
                "highlight.json",
                "highlightRule.json",
                "bookSource.json",
                "rssSources.json",
                "rssStar.json",
                "sourceSub.json",
                "cookies.json",
                "runtimeSourceCache.json",
                "replaceRule.json",
                "txtTocRule.json",
                "httpTTS.json",
                "keyboardAssists.json",
                "dictRule.json",
                "autoTask.json",
                "servers.json",
                "directLinkUploadRule.json",
                "coverRule.json",
                "readRecord.json",
                "searchHistory.json",
                "readingFonts.json",
                "readConfig.json",
                "shareReadConfig.json",
                "themeConfig.json",
                "config.xml",
                "videoConfig.xml",
            ),
            allFiles,
        )
    }

    @Test
    fun readingFontsCanBeSelectedWithoutSettings() {
        assertEquals(listOf("readingFonts.json"), selectedBackupFileNames { it == "backupReadingFonts" })
    }

    @Test
    fun readingFontsOnlyIncludeDirectSupportedFilesWithAManifest() = withTempDirectory { root ->
        val fonts = root.resolve("font").apply { mkdirs() }
        fonts.resolve("body.ttf").writeText("123")
        fonts.resolve("Title.OTF").writeText("45")
        fonts.resolve(".hidden.ttf").writeText("hidden")
        fonts.resolve("partial.part").writeText("unrelated")
        fonts.resolve("nested").apply { mkdirs() }.resolve("another.ttf").writeText("nested")
        assertEquals(0L, requiredReadingFontBytes(root))
        root.resolve(readingFontManifest).writeText("[]")
        assertEquals(5L, requiredReadingFontBytes(root))
    }

    @Test
    fun readingFontRemappingPreservesUnrelatedPathsAndUnknownStyleFields() {
        val old = "/old/files/font/正文.ttf"
        val new = "/new/files/font/正文 (1).ttf"
        val json = """{"textFont":"$old","titleFont":"content://external/正文.ttf","fontPath":"$old","other":"$old"}"""
        val restored = JsonParser.parseString(remapReadingFonts(json, mapOf(old to new))).asJsonObject
        assertEquals(new, restored["textFont"].asString)
        assertEquals(new, restored["fontPath"].asString)
        assertEquals("content://external/正文.ttf", restored["titleFont"].asString)
        assertEquals(old, restored["other"].asString)
    }

    @Test
    fun readingFontPreparationStagesOnlySupportedDirectFonts() = withTempDirectory { root ->
        val external = root.resolve("external").apply { mkdirs() }
        val fonts = external.resolve("font").apply { mkdirs() }
        fonts.resolve("body.ttf").writeText("valid")
        fonts.resolve("Title.OTF").writeText("valid")
        fonts.resolve(".hidden.ttf").writeText("valid")
        fonts.resolve("invalid.ttf").writeText("bad")
        fonts.resolve("partial.part").writeText("valid")
        fonts.resolve("nested").apply { mkdirs() }.resolve("another.ttf").writeText("valid")
        val backup = root.resolve("backup")

        val staged = prepareReadingFonts(external, backup) { it.readText() == "valid" }

        assertNotNull(staged)
        assertEquals(listOf("Title.OTF", "body.ttf"), staged!!.list()?.sorted())
        assertFalse(staged.resolve("invalid.ttf").exists())
        assertFalse(staged.resolve(".hidden.ttf").exists())
        assertFalse(staged.resolve("partial.part").exists())
        assertFalse(staged.resolve("nested").exists())
        val manifest = GSON.fromJsonArray<String>(backup.resolve(readingFontManifest).readText()).getOrThrow()
        assertEquals(
            listOf(
                File(external, "font/Title.OTF").absolutePath,
                File(external, "font/body.ttf").absolutePath,
            ),
            manifest,
        )
        assertEquals(10L, requiredReadingFontBytes(backup))
    }

    @Test
    fun readingFontPreparationWithoutFontsKeepsAnEmptyManifest() = withTempDirectory { root ->
        val external = root.resolve("external").apply { mkdirs() }
        external.resolve("font").apply { mkdirs() }.resolve("invalid.ttf").writeText("bad")
        val backup = root.resolve("backup")

        assertNull(prepareReadingFonts(external, backup) { false })
        assertEquals("[]", backup.resolve(readingFontManifest).readText())
        assertFalse(backup.resolve("font").exists())
        assertEquals(0L, requiredReadingFontBytes(backup))
    }

    @Test
    fun readingFontRestoreReadsOnlyArchiveFontsAndRemapsConflicts() = withTempDirectory { root ->
        val backup = root.resolve("backup").apply { mkdirs() }
        val archiveFonts = backup.resolve("font").apply { mkdirs() }
        archiveFonts.resolve("body.ttf").writeText("archived")
        archiveFonts.resolve("fresh.ttf").writeText("fresh")
        archiveFonts.resolve(".hidden.ttf").writeText("hidden")
        archiveFonts.resolve("partial.part").writeText("partial")
        val oldFresh = root.resolve("old/files/font/fresh.ttf").absolutePath
        val oldOutside = root.resolve("old/files/font/outside.ttf").absolutePath
        // The manifest path is only a lookup key: the decoy at that path must never be read.
        val decoy = root.resolve("decoy/font/body.ttf").apply {
            parentFile?.mkdirs()
            writeText("decoy")
        }
        val oldBody = decoy.absolutePath
        backup.resolve(readingFontManifest).writeText(
            GSON.toJson(
                listOf(
                    oldBody,
                    oldFresh,
                    oldOutside,
                    "relative/font/body.ttf",
                    root.resolve("old/files/other/body.ttf").absolutePath,
                )
            )
        )
        val external = root.resolve("external").apply { mkdirs() }
        val installedFonts = external.resolve("font").apply { mkdirs() }
        installedFonts.resolve("body.ttf").writeText("keep local")

        val paths = restoreReadingFonts(backup, external) { it.readText() != "hidden" }

        val installedBody = installedFonts.resolve("body (1).ttf")
        val installedFresh = installedFonts.resolve("fresh.ttf")
        assertEquals("keep local", installedFonts.resolve("body.ttf").readText())
        assertEquals("archived", installedBody.readText())
        assertEquals("fresh", installedFresh.readText())
        assertEquals("decoy", decoy.readText())
        assertFalse(installedFonts.resolve(".hidden.ttf").exists())
        assertFalse(installedFonts.resolve("partial.part").exists())
        assertFalse(installedFonts.resolve("body (2).ttf").exists())
        assertEquals(
            mapOf(
                oldBody to installedBody.absolutePath,
                oldFresh to installedFresh.absolutePath,
            ),
            paths,
        )
    }

    @Test
    fun readingFontRestoreRejectsMalformedManifestAndInvalidArchive() = withTempDirectory { root ->
        val backup = root.resolve("backup").apply { mkdirs() }
        val external = root.resolve("external").apply { mkdirs() }
        val oldBody = root.resolve("old/files/font/body.ttf").absolutePath
        backup.resolve("font").apply { mkdirs() }.resolve("body.ttf").writeText("font")
        backup.resolve(readingFontManifest).writeText("""{"path":"$oldBody"}""")
        assertThrows(Exception::class.java) {
            restoreReadingFonts(backup, external) { true }
        }
        backup.resolve(readingFontManifest).writeText(GSON.toJson(listOf(oldBody)))
        assertThrows(IllegalArgumentException::class.java) {
            restoreReadingFonts(backup, external) { false }
        }
        assertFalse(File(external, "font/body.ttf").exists())
        assertTrue(File(external, "font").listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun readingFontSnapshotRollbackRemovesOnlyNewlyInstalledFonts() = withTempDirectory { root ->
        val backup = root.resolve("backup").apply { mkdirs() }
        val archiveFonts = backup.resolve("font").apply { mkdirs() }
        archiveFonts.resolve("body.ttf").writeText("archived")
        archiveFonts.resolve("fresh.ttf").writeText("fresh")
        backup.resolve(readingFontManifest).writeText(
            GSON.toJson(
                listOf(
                    root.resolve("old/files/font/body.ttf").absolutePath,
                    root.resolve("old/files/font/fresh.ttf").absolutePath,
                )
            )
        )
        val external = root.resolve("external").apply { mkdirs() }
        val fonts = external.resolve("font").apply { mkdirs() }
        fonts.resolve("body.ttf").writeText("keep local")
        val snapshot = RestoreStateSnapshot { _, _ -> }

        val paths = restoreReadingFontsWithSnapshot(snapshot, backup, external) { true }

        val installedBody = fonts.resolve("body (1).ttf")
        val installedFresh = fonts.resolve("fresh.ttf")
        assertTrue(installedBody.exists())
        assertTrue(installedFresh.exists())
        assertEquals(2, paths.size)

        snapshot.rollback()

        assertFalse(installedBody.exists())
        assertFalse(installedFresh.exists())
        assertEquals("keep local", fonts.resolve("body.ttf").readText())
        assertEquals(listOf("body.ttf"), fonts.list()?.sorted())
    }

    @Test
    fun readingFontSnapshotRollbackRemovesDirectoryCreatedByRestore() = withTempDirectory { root ->
        val backup = root.resolve("backup").apply { mkdirs() }
        backup.resolve("font").apply { mkdirs() }.resolve("body.ttf").writeText("archived")
        backup.resolve(readingFontManifest).writeText(
            GSON.toJson(listOf(root.resolve("old/files/font/body.ttf").absolutePath))
        )
        val external = root.resolve("external").apply { mkdirs() }
        val snapshot = RestoreStateSnapshot { _, _ -> }

        restoreReadingFontsWithSnapshot(snapshot, backup, external) { true }

        assertTrue(File(external, "font/body.ttf").exists())
        snapshot.rollback()
        assertFalse(File(external, "font").exists())
    }

    @Test
    fun cookiesAreOptInBackupContent() {
        assertEquals(
            listOf("cookies.json"),
            selectedBackupFileNames { it == "backupCookies" },
        )
    }

    @Test
    fun sourceVariablesAreOptInBackupContent() {
        assertEquals(
            listOf("runtimeSourceCache.json"),
            selectedBackupFileNames { it == "backupSourceVariables" },
        )
    }

    @Test
    fun onlyReferencedInternalBackgroundsArePreparedForBackup() = withTempDirectory { root ->
        val externalRoot = root.resolve("external")
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        backupRoot.resolve("bg/stale.png").apply {
            parentFile?.mkdirs()
            writeText("stale")
        }
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/cover.png").writeText("cover")
        externalRoot.resolve("bg").mkdirs()
        val kept = externalRoot.resolve("bg/kept.png").apply { writeText("kept") }
        val shared = externalRoot.resolve("bg/shared.png").apply { writeText("shared") }
        val orphan = externalRoot.resolve("bg/orphan.png").apply { writeText("orphan") }
        val outside = root.resolve("outside.png").apply { writeText("outside") }

        val directories = prepareBackupMediaDirectories(
            externalRoot,
            backupRoot,
            listOf(
                kept.name,
                shared.absolutePath,
                shared.absolutePath,
                outside.absolutePath,
                externalRoot.resolve("bg/../../outside.png").path,
            ),
        )

        assertEquals(listOf("covers", "bg"), directories.map { it.name })
        assertEquals(
            listOf("kept.png", "shared.png"),
            backupRoot.resolve("bg").list()?.sorted(),
        )
        assertEquals("kept", backupRoot.resolve("bg/kept.png").readText())
        assertEquals("shared", backupRoot.resolve("bg/shared.png").readText())
        assertFalse(backupRoot.resolve("bg/orphan.png").exists())
        assertFalse(backupRoot.resolve("bg/outside.png").exists())
        assertTrue(orphan.exists())
    }

    @Test
    fun coverCategoriesArePreparedIndependently() = withTempDirectory { root ->
        val externalRoot = root.resolve("external")
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        backupRoot.resolve("bg/stale.png").apply {
            parentFile?.mkdirs()
            writeText("stale")
        }
        val covers = externalRoot.resolve("covers").apply { mkdirs() }
        val persisted = covers.resolve("0123456789abcdef0123456789abcdef.cover")
            .apply { writeText("persisted") }
        val custom = covers.resolve("custom.png").apply { writeText("custom") }

        prepareBackupMediaDirectories(
            externalRoot,
            backupRoot,
            emptyList(),
            includePersistedCovers = false,
            includeOtherCovers = true,
            includeBackgrounds = false,
        )
        assertFalse(backupRoot.resolve("covers/${persisted.name}").exists())
        assertEquals("custom", backupRoot.resolve("covers/${custom.name}").readText())

        prepareBackupMediaDirectories(
            externalRoot,
            backupRoot,
            emptyList(),
            includePersistedCovers = true,
            includeOtherCovers = false,
            includeBackgrounds = false,
        )
        assertEquals("persisted", backupRoot.resolve("covers/${persisted.name}").readText())
        assertFalse(backupRoot.resolve("covers/${custom.name}").exists())
        assertFalse(backupRoot.resolve("bg").exists())
    }

    @Test
    fun `restored cover paths follow the current external files directory`() =
        withTempDirectory { root ->
            val backupRoot = root.resolve("backup").apply { mkdirs() }
            backupRoot.resolve("covers/hash.cover").apply {
                parentFile?.mkdirs()
                writeText("cover")
            }
            val externalRoot = root.resolve("external")
            val oldPath = root.resolve("old/external/covers/hash.cover").absolutePath

            assertEquals(
                externalRoot.resolve("covers/hash.cover").absolutePath,
                remapRestoredCoverPath(oldPath, backupRoot, externalRoot),
            )
            assertEquals(
                "https://images.example/covers/hash.cover",
                remapRestoredCoverPath(
                    "https://images.example/covers/hash.cover",
                    backupRoot,
                    externalRoot,
                ),
            )

            backupRoot.resolve("covers/hash.cover").delete()
            externalRoot.resolve("covers/hash.cover").apply {
                parentFile?.mkdirs()
                writeText("current")
            }
            assertEquals(
                externalRoot.resolve("covers/hash.cover").absolutePath,
                remapRestoredCoverPath(oldPath, backupRoot, externalRoot),
            )
            externalRoot.resolve("covers/hash.cover").delete()
            assertNull(remapRestoredCoverPath(oldPath, backupRoot, externalRoot))
        }

    @Test
    fun restoreMergesDirectoryAfterStagingCompletes() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup")
        val externalRoot = root.resolve("external")
        backupRoot.resolve("covers").mkdirs()
        backupRoot.resolve("covers/new.png").writeText("new")
        backupRoot.resolve("covers/shared.png").writeText("backup")
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/old.png").writeText("old")
        externalRoot.resolve("covers/shared.png").writeText("current")

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers").getOrThrow()
        )
        assertEquals("new", externalRoot.resolve("covers/new.png").readText())
        assertEquals("old", externalRoot.resolve("covers/old.png").readText())
        assertEquals("backup", externalRoot.resolve("covers/shared.png").readText())
        assertFalse(externalRoot.resolve(".covers.restore").exists())
        assertFalse(externalRoot.resolve(".covers.previous").exists())
    }

    @Test
    fun missingBackupDirectoryLeavesCurrentFilesUntouched() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        val externalRoot = root.resolve("external")
        externalRoot.resolve("bg").mkdirs()
        externalRoot.resolve("bg/current.png").writeText("current")

        assertFalse(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "bg").getOrThrow()
        )
        assertEquals("current", externalRoot.resolve("bg/current.png").readText())
    }

    @Test
    fun interruptedRestoreRecoversPreviousDirectory() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        val externalRoot = root.resolve("external")
        externalRoot.resolve(".covers.previous").mkdirs()
        externalRoot.resolve(".covers.previous/current.png").writeText("current")

        assertFalse(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers").getOrThrow()
        )
        assertEquals("current", externalRoot.resolve("covers/current.png").readText())
        assertFalse(externalRoot.resolve(".covers.previous").exists())
    }

    @Test
    fun retryMergesPreviousCurrentAndBackupDirectories() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup")
        val externalRoot = root.resolve("external")
        backupRoot.resolve("covers").mkdirs()
        backupRoot.resolve("covers/backup.png").writeText("backup")
        backupRoot.resolve("covers/shared.png").writeText("backup")
        externalRoot.resolve(".covers.previous").mkdirs()
        externalRoot.resolve(".covers.previous/previous.png").writeText("previous")
        externalRoot.resolve(".covers.previous/shared.png").writeText("previous")
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/current.png").writeText("current")
        externalRoot.resolve("covers/shared.png").writeText("current")

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers").getOrThrow()
        )
        assertEquals("previous", externalRoot.resolve("covers/previous.png").readText())
        assertEquals("current", externalRoot.resolve("covers/current.png").readText())
        assertEquals("backup", externalRoot.resolve("covers/backup.png").readText())
        assertEquals("backup", externalRoot.resolve("covers/shared.png").readText())
        assertFalse(externalRoot.resolve(".covers.previous").exists())
    }

    @Test
    fun retryMergesPreviousAndCurrentWithoutBackupMedia() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        val externalRoot = root.resolve("external")
        externalRoot.resolve(".covers.previous").mkdirs()
        externalRoot.resolve(".covers.previous/previous.png").writeText("previous")
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/current.png").writeText("current")

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers").getOrThrow()
        )
        assertEquals("previous", externalRoot.resolve("covers/previous.png").readText())
        assertEquals("current", externalRoot.resolve("covers/current.png").readText())
        assertFalse(externalRoot.resolve(".covers.previous").exists())
    }

    @Test
    fun theOriginalDirectoryIsKeptUntilTheRestoreCommits() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        backupRoot.resolve("covers").mkdirs()
        backupRoot.resolve("covers/new.cover").writeText("new")
        val externalRoot = root.resolve("external")
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/old.cover").writeText("old")

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers", keepPrevious = true).getOrThrow()
        )
        // 合并结果已经生效，合并前的原目录仍然保留
        assertTrue(externalRoot.resolve("covers/new.cover").exists())
        assertTrue(externalRoot.resolve(".covers.previous/old.cover").exists())
        assertFalse(externalRoot.resolve(".covers.previous/new.cover").exists())

        discardRetainedMediaRestore(externalRoot, "covers")

        assertFalse(externalRoot.resolve(".covers.previous").exists())
        assertEquals(listOf("new.cover", "old.cover"), externalRoot.resolve("covers").list()!!.sorted())
    }

    @Test
    fun undoPutsBackTheMediaDirectoryThatExistedBeforeTheRestore() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        backupRoot.resolve("bg").mkdirs()
        backupRoot.resolve("bg/shared.png").writeText("backup")
        backupRoot.resolve("bg/added.png").writeText("added")
        val externalRoot = root.resolve("external")
        externalRoot.resolve("bg").mkdirs()
        externalRoot.resolve("bg/shared.png").writeText("current")
        externalRoot.resolve("bg/kept.png").writeText("kept")

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "bg", keepPrevious = true).getOrThrow()
        )
        assertEquals("backup", externalRoot.resolve("bg/shared.png").readText())
        assertTrue(externalRoot.resolve("bg/added.png").exists())

        undoRetainedMediaRestore(externalRoot, "bg", existedBefore = true)

        // 被备份覆盖的文件换回原内容，备份新增的文件被移除，原有文件不受影响
        assertEquals(listOf("kept.png", "shared.png"), externalRoot.resolve("bg").list()!!.sorted())
        assertEquals("current", externalRoot.resolve("bg/shared.png").readText())
        assertFalse(externalRoot.resolve(".bg.previous").exists())
        assertFalse(externalRoot.resolve(".bg.undo").exists())
        assertFalse(externalRoot.resolve(".bg.restore").exists())
    }

    @Test
    fun undoRemovesAMediaDirectoryCreatedByTheRestore() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        backupRoot.resolve("covers").mkdirs()
        backupRoot.resolve("covers/new.cover").writeText("new")
        val externalRoot = root.resolve("external").apply { mkdirs() }

        assertTrue(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers", keepPrevious = true).getOrThrow()
        )
        assertTrue(externalRoot.resolve("covers/new.cover").exists())

        undoRetainedMediaRestore(externalRoot, "covers", existedBefore = false)

        assertFalse(externalRoot.resolve("covers").exists())
    }

    @Test
    fun undoWithoutAChangedDirectoryLeavesTheMergedResultAlone() = withTempDirectory { root ->
        val backupRoot = root.resolve("backup").apply { mkdirs() }
        val externalRoot = root.resolve("external")
        externalRoot.resolve("covers").mkdirs()
        externalRoot.resolve("covers/old.cover").writeText("old")

        assertFalse(
            restoreBackupMediaDirectory(backupRoot, externalRoot, "covers", keepPrevious = true).getOrThrow()
        )
        undoRetainedMediaRestore(externalRoot, "covers", existedBefore = true)

        assertEquals("old", externalRoot.resolve("covers/old.cover").readText())
        assertFalse(externalRoot.resolve(".covers.previous").exists())
    }

    private fun withTempDirectory(block: (java.io.File) -> Unit) {
        val root = Files.createTempDirectory("backup-media-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
