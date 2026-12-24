package jp.handwriting.note.storage

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryPreferencesTest {
    @Test fun validatesDeepFolderTreesRegardlessOfOrder() {
        val folders = List(2_000) { index ->
            NoteFolder(UUID(0, index + 1L).toString(), "Folder ${index + 1}",
                if (index == 0) null else UUID(0, index.toLong()).toString())
        }
        val reversed = folders.asReversed()
        val value = LibraryPreferences(folders = reversed)
        assertEquals(folders.joinToString(" / ") { it.name }, value.path(folders.last().id))
        assertEquals(emptyList<NoteFolder>(), value.breadcrumb(null))
        assertEquals(listOf(folders.first()), value.breadcrumb(folders.first().id))
        assertEquals(folders.take(2), value.breadcrumb(folders[1].id))
        assertThrows(IllegalArgumentException::class.java) {
            LibraryPreferences(folders = reversed.dropLast(1) + folders.first().copy(parent = folders.last().id))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LibraryPreferences(folders = reversed.dropLast(1))
        }
    }

    @Test fun compactGridSurvivesRestartAndVersionThirteenDefaultsToStandard() {
        val file = File(temp.newFolder(), "library.hwp")
        assertFalse(LibraryPreferencesFile(file).read().compactGrid)
        for (compact in listOf(false, true)) {
            val value = LibraryPreferences(grid = true, compactGrid = compact)
            LibraryPreferencesFile(file).write(value)
            assertEquals(value, LibraryPreferencesFile(file).read())
        }
        val old = NoteFiles.readEnvelope(file).dropLast(5).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(13)
        NoteFiles.atomicWrite(file, old)
        assertEquals(LibraryPreferences(), LibraryPreferencesFile(file).read())
    }

    @Test fun gridColumnsSurviveRestartAndVersionTwelveUsesDefaults() {
        val file = File(temp.newFolder(), "library.hwp")
        for (portrait in listOf(GRID_COLUMNS_RANGE.first, 3, DEFAULT_GRID_COLUMNS_PORTRAIT, GRID_COLUMNS_RANGE.last)) {
            for (landscape in listOf(GRID_COLUMNS_RANGE.first, 5, DEFAULT_GRID_COLUMNS_LANDSCAPE, GRID_COLUMNS_RANGE.last)) {
                val value = LibraryPreferences(gridColumnsPortrait = portrait, gridColumnsLandscape = landscape)
                LibraryPreferencesFile(file).write(value)
                assertEquals(value, LibraryPreferencesFile(file).read())
            }
        }
        val old = NoteFiles.readEnvelope(file).dropLast(13).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(12)
        NoteFiles.atomicWrite(file, old)
        assertEquals(LibraryPreferences(), LibraryPreferencesFile(file).read())
    }

    @Test fun invalidGridColumnsAreRejected() {
        for (invalid in listOf(-1, 0, GRID_COLUMNS_RANGE.last + 1)) {
            assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(gridColumnsPortrait = invalid) }
            assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(gridColumnsLandscape = invalid) }
        }
    }

    @Test fun previewSizeAndHandlePositionSurviveRestartAndOldSettingsKeepDefaults() {
        val file = File(temp.newFolder(), "library.hwp")
        for (width in listOf(0f, 80f, 240.5f, 600f)) {
            for (position in listOf(0f, 0.35f, 1f)) {
                val value = LibraryPreferences(previewOnRight = true, previewWidthDp = width, previewHandlePosition = position)
                LibraryPreferencesFile(file).write(value)
                assertEquals(value, LibraryPreferencesFile(file).read())
            }
        }
        val old = NoteFiles.readEnvelope(file).dropLast(21).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(11)
        NoteFiles.atomicWrite(file, old)
        assertEquals(LibraryPreferences(previewOnRight = true), LibraryPreferencesFile(file).read())
    }

    @Test fun invalidPreviewLayoutIsRejected() {
        for (width in listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(previewWidthDp = width) }
        }
        for (position in listOf(-0.1f, 1.1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(previewHandlePosition = position) }
        }
    }

    @Test fun previewSideSurvivesRestartAndVersionTenDefaultsToLeft() {
        val file = File(temp.newFolder(), "library.hwp")
        assertFalse(LibraryPreferencesFile(file).read().previewOnRight)
        for (right in listOf(false, true)) {
            val value = LibraryPreferences(previewOnRight = right)
            LibraryPreferencesFile(file).write(value)
            assertEquals(value, LibraryPreferencesFile(file).read())
        }
        val old = NoteFiles.readEnvelope(file).dropLast(22).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(10)
        NoteFiles.atomicWrite(file, old)
        assertEquals(LibraryPreferences(), LibraryPreferencesFile(file).read())
    }
    @Test fun removedScrollbarSideIsIgnoredWithoutLosingPreviewSide() {
        val file = File(temp.newFolder(), "library.hwp")
        val value = LibraryPreferences(previewOnRight = true)
        for (left in listOf(false, true)) {
            LibraryPreferencesFile(file).write(value)
            val bytes = NoteFiles.readEnvelope(file)
            bytes[bytes.lastIndex - 22] = if (left) 1 else 0
            NoteFiles.atomicWrite(file, bytes)
            assertEquals(value, LibraryPreferencesFile(file).read())
            val versionTen = bytes.dropLast(22).toByteArray()
            java.nio.ByteBuffer.wrap(versionTen).putInt(10)
            NoteFiles.atomicWrite(file, versionTen)
            assertEquals(LibraryPreferences(), LibraryPreferencesFile(file).read())
        }
        LibraryPreferencesFile(file).write(value)
        val old = NoteFiles.readEnvelope(file).dropLast(23).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(9)
        NoteFiles.atomicWrite(file, old)
        assertEquals(LibraryPreferences(), LibraryPreferencesFile(file).read())
    }

    @Test fun removedCaptureShareChoiceIsIgnoredInVersionSix() {
        val file = File(temp.newFolder(), "library.hwp")
        val current = LibraryPreferences(theme = AppThemeMode.DARK, amoled = true)
        LibraryPreferencesFile(file).write(current)
        assertEquals(current, LibraryPreferencesFile(file).read())
        val currentBytes = NoteFiles.readEnvelope(file).dropLast(39).toByteArray()
        for (oldChoice in listOf(0, 1)) {
            val versionSix = (currentBytes + byteArrayOf(oldChoice.toByte())).also { java.nio.ByteBuffer.wrap(it).putInt(6) }
            NoteFiles.atomicWrite(file, versionSix)
            assertEquals(current, LibraryPreferencesFile(file).read())
        }
    }
    @Test fun everyCacheModeSurvivesRestartAndVersionSevenUsesNearby() {
        val file = File(temp.newFolder(), "library.hwp")
        jp.handwriting.note.editor.StrokeCacheMode.entries.forEach { mode ->
            val value = LibraryPreferences(strokeCache = mode)
            LibraryPreferencesFile(file).write(value)
            assertEquals(value, LibraryPreferencesFile(file).read())
        }
        val old = NoteFiles.readEnvelope(file).dropLast(39).toByteArray()
        java.nio.ByteBuffer.wrap(old).putInt(7)
        NoteFiles.atomicWrite(file, old)
        assertEquals(jp.handwriting.note.editor.StrokeCacheMode.NEARBY, LibraryPreferencesFile(file).read().strokeCache)
    }
    @get:Rule val temp = TemporaryFolder()
    @Test fun everyThemeChoiceSurvivesRestart() {
        val file = File(temp.newFolder(), "library.hwp")
        AppThemeMode.entries.forEach { mode -> listOf(false, true).forEach { amoled ->
            val value = LibraryPreferences(theme = mode, amoled = amoled, grid = false, paper = NotePaper(pattern = PaperPattern.COLLEGE_RULED, lineColor = 0x40123456, marginColor = 0x80123456.toInt(), marginWidth = 6f, marginOffset = 176f))
            LibraryPreferencesFile(file).write(value)
            assertEquals(value, LibraryPreferencesFile(file).read())
        } }
    }
    @Test fun versionFourMigratesEveryThemeAndSeparatesTheOledFlag() {
        val file = File(temp.newFolder(), "library.hwp")
        for (themeId in 0..3) {
            val bytes = java.io.ByteArrayOutputStream().also { buffer -> java.io.DataOutputStream(buffer).use { out ->
                out.writeInt(4); out.writeBoolean(true)
                out.writeInt(0xFF112233.toInt()); out.writeInt(PaperPattern.PLAIN.ordinal); out.writeInt(0x40445566); out.writeInt(48)
                out.writeFloat(2.5f); out.writeBoolean(false)
                repeat(4) { out.writeInt(0) } // Folders, locations, sorts, manual orders.
                out.writeInt(themeId)
            } }.toByteArray()
            NoteFiles.atomicWrite(file, bytes)
            val value = LibraryPreferencesFile(file).read()
            assertEquals(AppThemeMode.entries[minOf(themeId, 2)], value.theme)
            assertEquals(themeId == 3, value.amoled)
            assertEquals(0xFF112233.toInt(), value.paper.color)
            LibraryPreferencesFile(file).write(value)
            assertEquals(value, LibraryPreferencesFile(file).read())
        }
    }
    @Test fun versionThreeKeepsFoldersAndManualSortAndDefaultsToSystemTheme() {
        val folder = UUID.randomUUID().toString(); val note = UUID.randomUUID().toString()
        val file = File(temp.newFolder(), "library.hwp")
        val bytes = java.io.ByteArrayOutputStream().also { buffer -> java.io.DataOutputStream(buffer).use { out ->
            out.writeInt(3); out.writeBoolean(false)
            out.writeInt(0xFF112233.toInt()); out.writeInt(PaperPattern.DOTS.ordinal); out.writeInt(0x40445566); out.writeInt(48)
            out.writeFloat(2.5f); out.writeBoolean(true)
            out.writeInt(1); out.writeUTF(folder); out.writeUTF("folder"); out.writeUTF(""); out.writeInt(0xFF123456.toInt())
            out.writeInt(1); out.writeUTF(note); out.writeUTF(folder)
            out.writeInt(1); out.writeUTF(folder); out.writeInt(NoteSort.MANUAL.ordinal)
            out.writeInt(1); out.writeUTF(folder); out.writeInt(1); out.writeUTF(note)
        } }.toByteArray()
        NoteFiles.atomicWrite(file, bytes)
        val value = LibraryPreferencesFile(file).read()
        assertEquals(AppThemeMode.SYSTEM, value.theme)
        assertEquals(folder, value.locations[note]); assertEquals(listOf(note), value.orders[folder])
        assertEquals(NoteSort.MANUAL, value.sortFor(folder)); assertEquals(0xFF123456.toInt(), value.folders.single().color)
        assertEquals(0x40445566, value.paper.lineColor)
        LibraryPreferencesFile(file).write(value.copy(theme = AppThemeMode.DARK, amoled = true))
        assertEquals(value.copy(theme = AppThemeMode.DARK, amoled = true), LibraryPreferencesFile(file).read())
    }
    @Test fun changingDirectionKeepsTheSelectedSortField() {
        for (sort in NoteSort.entries) {
            assertEquals(sort.field, sort.direction(true).field)
            assertEquals(sort.field, sort.direction(false).field)
            if (sort != NoteSort.MANUAL) { assertTrue(sort.direction(true).descending); assertFalse(sort.direction(false).descending) }
        }
        assertEquals(NoteSort.MANUAL, NoteSort.MANUAL.direction(true))
    }
    @Test fun nestedFoldersMoveAndDisplayAndPaperSurviveRestart() {
        val file = File(temp.newFolder(), "library.hwp")
        val root = LibraryPreferences().added("数学", null)
        val parent = root.folders.single().id
        val nested = root.added("解析", parent)
        val child = nested.folders.last().id; val note = UUID.randomUUID().toString()
        val value = nested.moved(note, child).copy(grid = false, paper = NotePaper(0xFF102030.toInt(), PaperPattern.GRID, 0xFF607080.toInt(), 40, 3.25f), suppressPenGestures = true)
        LibraryPreferencesFile(file).write(value)
        assertEquals(value, LibraryPreferencesFile(file).read())
        assertEquals("数学 / 解析", value.path(child))
        assertEquals(parent, value.moved(note, parent).locations[note])
        assertFalse(value.moved(note, null).locations.containsKey(note))
        assertThrows(IllegalArgumentException::class.java) { value.removedFolder(child) }
        assertEquals(1, value.moved(note, null).removedFolder(child).folders.size)
        assertThrows(IllegalArgumentException::class.java) { value.removedFolder(parent) }
    }
    @Test fun versionOneLibraryPreservesThePaperAndDefaultsToNormalPenGestures() {
        val file = File(temp.newFolder(), "library.hwp")
        val bytes = java.io.ByteArrayOutputStream().also { buffer -> java.io.DataOutputStream(buffer).use { out ->
            out.writeInt(1); out.writeBoolean(false)
            out.writeInt(0xFF112233.toInt()); out.writeInt(PaperPattern.DOTS.ordinal); out.writeInt(0xFF445566.toInt()); out.writeInt(48)
            out.writeInt(0); out.writeInt(0)
        } }.toByteArray()
        NoteFiles.atomicWrite(file, bytes)
        val value = LibraryPreferencesFile(file).read()
        assertFalse(value.grid); assertFalse(value.suppressPenGestures)
        assertEquals(NotePaper(0xFF112233.toInt(), PaperPattern.DOTS, 0xFF445566.toInt(), 48, 1f), value.paper)
        LibraryPreferencesFile(file).write(value); assertEquals(value, LibraryPreferencesFile(file).read())
    }
    @Test fun corruptOrMissingSettingsRecoverPreviousCommittedLibrary() {
        val file = File(temp.newFolder(), "library.hwp")
        val before = LibraryPreferences().added("講義", null)
        LibraryPreferencesFile(file).write(before); LibraryPreferencesFile(file).write(before.copy(grid = false))
        file.writeBytes(byteArrayOf(0))
        assertEquals(before, LibraryPreferencesFile(file).read())
        assertTrue(file.delete()); assertEquals(before, LibraryPreferencesFile(file).read())
    }
    @Test fun danglingLocationsAndCyclicOrDuplicateFoldersAreRejected() {
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString()
        assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(listOf(NoteFolder(a, "a", b))) }
        assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(listOf(NoteFolder(a, "a", b), NoteFolder(b, "b", a))) }
        assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(listOf(NoteFolder(a, "a"), NoteFolder(a, "b"))) }
        assertThrows(IllegalArgumentException::class.java) { LibraryPreferences(locations = mapOf(a to b)) }
        assertThrows(IllegalArgumentException::class.java) { NotePaper(color = 0x00112233) }
        assertThrows(IllegalArgumentException::class.java) { NotePaper(spacing = 0) }
        assertThrows(IllegalArgumentException::class.java) { NotePaper(lineWidth = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { NotePaper(lineWidth = 0f) }
    }
    @Test fun allSevenSortsAndManualOrderAreIndependentForEveryFolder() {
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString(); val c = UUID.randomUUID().toString()
        val folder = UUID.randomUUID().toString()
        val notes = listOf(NoteSummary(a, "Bravo", 30, 0, createdAt = 10), NoteSummary(b, "alpha", 10, 0, createdAt = 30), NoteSummary(c, "Charlie", 20, 0, createdAt = 20))
        val value = LibraryPreferences(folders = listOf(NoteFolder(folder, "folder"))).reordered(null, listOf(c, a, b))
        val expected = mapOf(NoteSort.NAME_ASC to listOf(b, a, c), NoteSort.NAME_DESC to listOf(c, a, b),
            NoteSort.CREATED_ASC to listOf(a, c, b), NoteSort.CREATED_DESC to listOf(b, c, a),
            NoteSort.UPDATED_ASC to listOf(b, c, a), NoteSort.UPDATED_DESC to listOf(a, c, b), NoteSort.MANUAL to listOf(c, a, b))
        expected.forEach { (sort, ids) ->
            val setting = value.copy(sorts = mapOf("" to sort, folder to NoteSort.NAME_ASC))
            assertEquals(ids, setting.sorted(notes.reversed(), null).map { it.id })
            assertEquals(NoteSort.NAME_ASC, setting.sortFor(folder))
            assertTrue(setting.sorted(notes, folder).isEmpty())
        }
    }
    @Test fun folderColorsSortsManualOrdersAndRgbaSurviveRestart() {
        val folder = UUID.randomUUID().toString(); val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString()
        val value = LibraryPreferences(folders = listOf(NoteFolder(folder, "blue", color = 0xFF123456.toInt())),
            paper = NotePaper(pattern = PaperPattern.COLLEGE_RULED, lineColor = 0x40123456, marginColor = 0x80123456.toInt(), marginWidth = 6f, marginOffset = 176f), locations = mapOf(b to folder),
            sorts = mapOf("" to NoteSort.NAME_DESC, folder to NoteSort.MANUAL), orders = mapOf("" to listOf(a), folder to listOf(b)))
        val file = File(temp.newFolder(), "library.hwp")
        LibraryPreferencesFile(file).write(value)
        assertEquals(value, LibraryPreferencesFile(file).read())
        val moved = value.moved(a, folder)
        assertEquals(emptyList<String>(), moved.orders[""])
        assertEquals(listOf(b, a), moved.orders[folder])
        assertEquals(NoteSort.NAME_DESC, moved.sortFor(null))
        assertEquals(folder, moved.locations[a])
        assertEquals(listOf(a), moved.moved(a, null).orders[""])
    }
    @Test fun versionTwoLibraryKeepsFoldersAndPaperWhileAddingDefaultSortAndColor() {
        val folder = UUID.randomUUID().toString(); val note = UUID.randomUUID().toString()
        val file = File(temp.newFolder(), "library.hwp")
        val bytes = java.io.ByteArrayOutputStream().also { buffer -> java.io.DataOutputStream(buffer).use { out ->
            out.writeInt(2); out.writeBoolean(false)
            out.writeInt(0xFF112233.toInt()); out.writeInt(PaperPattern.DOTS.ordinal); out.writeInt(0xFF445566.toInt()); out.writeInt(48)
            out.writeFloat(2.5f); out.writeBoolean(true)
            out.writeInt(1); out.writeUTF(folder); out.writeUTF("folder"); out.writeUTF("")
            out.writeInt(1); out.writeUTF(note); out.writeUTF(folder)
        } }.toByteArray()
        NoteFiles.atomicWrite(file, bytes)
        val value = LibraryPreferencesFile(file).read()
        assertEquals(NoteSort.UPDATED_DESC, value.sortFor(folder)); assertTrue(value.orders.isEmpty())
        assertEquals(0xFFE9B949.toInt(), value.folders.single().color)
        assertEquals(folder, value.locations[note]); assertTrue(value.suppressPenGestures)
        assertEquals(2.5f, value.paper.lineWidth)
        LibraryPreferencesFile(file).write(value); assertEquals(value, LibraryPreferencesFile(file).read())
    }
    @Test fun removingEmptyFolderAlsoRemovesItsOrderAndSort() {
        val folder = UUID.randomUUID().toString()
        val value = LibraryPreferences(folders = listOf(NoteFolder(folder, "folder")), sorts = mapOf(folder to NoteSort.NAME_ASC), orders = mapOf(folder to emptyList()))
        val removed = value.removedFolder(folder)
        assertTrue(removed.sorts.isEmpty()); assertTrue(removed.orders.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { value.reordered(null, listOf(folder, folder)) }
        assertThrows(IllegalArgumentException::class.java) { value.copy(sorts = mapOf("invalid" to NoteSort.MANUAL)) }
    }

    @Test fun versionEightUsesDefaultMarginWithoutLosingCacheModeOrPaper() {
        val file = File(temp.newFolder(), "library.hwp")
        val value = LibraryPreferences(paper = NotePaper(pattern = PaperPattern.GRID),
            strokeCache = jp.handwriting.note.editor.StrokeCacheMode.entries.last())
        LibraryPreferencesFile(file).write(value)
        val bytes = NoteFiles.readEnvelope(file).dropLast(35).toByteArray()
        java.nio.ByteBuffer.wrap(bytes).putInt(8)
        NoteFiles.atomicWrite(file, bytes)
        assertEquals(value, LibraryPreferencesFile(file).read())
    }

    @Test fun folderReorderingPreservesOtherLevelsAndSurvivesRestart() {
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString(); val c = UUID.randomUUID().toString()
        val x = UUID.randomUUID().toString(); val y = UUID.randomUUID().toString()
        val initial = LibraryPreferences(folders = listOf(
            NoteFolder(a, "Alpha"), NoteFolder(x, "Child X", a), NoteFolder(b, "Bravo"), NoteFolder(y, "Child Y", a), NoteFolder(c, "Charlie"),
        ))
        assertEquals(listOf(a, b, c), initial.foldersIn(null).map { it.id })
        assertEquals(listOf(x, y), initial.foldersIn(a).map { it.id })

        val reorderedRoot = initial.reorderedFolders(null, listOf(c, a, b))
        assertEquals(FolderSort.MANUAL, reorderedRoot.folderSortFor(null))
        assertEquals(FolderSort.NAME_ASC, reorderedRoot.folderSortFor(a))
        assertEquals(listOf(c, a, b), reorderedRoot.foldersIn(null).map { it.id })
        assertEquals(listOf(x, y), reorderedRoot.foldersIn(a).map { it.id })
        assertEquals(reorderedRoot, reorderedRoot.reorderedFolders(null, listOf(c, a, b)))

        val reorderedChild = reorderedRoot.reorderedFolders(a, listOf(y, x))
        assertEquals(listOf(c, a, b), reorderedChild.foldersIn(null).map { it.id })
        assertEquals(listOf(y, x), reorderedChild.foldersIn(a).map { it.id })

        val file = File(temp.newFolder(), "library.hwp")
        LibraryPreferencesFile(file).write(reorderedChild)
        val restored = LibraryPreferencesFile(file).read()
        assertEquals(listOf(c, a, b), restored.foldersIn(null).map { it.id })
        assertEquals(listOf(y, x), restored.foldersIn(a).map { it.id })
        assertEquals(reorderedChild.folders, NotebookFolders.decode(NotebookFolders.encode(reorderedChild)).folders)
        assertEquals(reorderedChild.folderSorts, NotebookFolders.decode(NotebookFolders.encode(reorderedChild)).folderSorts)
        assertEquals(reorderedChild.folders, LibraryJson.decode(LibraryJson.encode(reorderedChild)).folders)
        assertEquals(reorderedChild.folderSorts, LibraryJson.decode(LibraryJson.encode(reorderedChild)).folderSorts)

        assertThrows(IllegalArgumentException::class.java) { initial.reorderedFolders(null, listOf(a, a)) }
        assertThrows(IllegalArgumentException::class.java) { initial.reorderedFolders(null, listOf(a, x)) }
        assertThrows(IllegalArgumentException::class.java) { initial.reorderedFolders(UUID.randomUUID().toString(), emptyList()) }
    }

    @Test fun folderSortsAreIndependentPerLevelAndVersionFourteenDefaultsToNameAsc() {
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString(); val c = UUID.randomUUID().toString()
        val x = UUID.randomUUID().toString(); val y = UUID.randomUUID().toString()
        val base = LibraryPreferences(folders = listOf(
            NoteFolder(a, "Bravo"), NoteFolder(b, "alpha"), NoteFolder(c, "Charlie"),
            NoteFolder(x, "Beta", a), NoteFolder(y, "alpha", a),
        ))
        assertEquals(listOf(b, a, c), base.foldersIn(null).map { it.id })
        assertEquals(listOf(y, x), base.foldersIn(a).map { it.id })
        val custom = base.copy(folderSorts = mapOf("" to FolderSort.NAME_DESC, a to FolderSort.MANUAL))
        assertEquals(listOf(c, a, b), custom.foldersIn(null).map { it.id })
        assertEquals(listOf(x, y), custom.foldersIn(a).map { it.id })
        assertEquals(FolderSort.NAME_ASC, FolderSort.NAME_DESC.direction(false))
        assertEquals(FolderSort.NAME_DESC, FolderSort.NAME_ASC.direction(true))
        assertEquals(FolderSort.MANUAL, FolderSort.MANUAL.direction(true))

        val file = File(temp.newFolder(), "library.hwp")
        LibraryPreferencesFile(file).write(custom)
        assertEquals(custom, LibraryPreferencesFile(file).read())
        val empty = LibraryPreferences()
        LibraryPreferencesFile(file).write(empty)
        val v14 = NoteFiles.readEnvelope(file).dropLast(4).toByteArray()
        java.nio.ByteBuffer.wrap(v14).putInt(14)
        NoteFiles.atomicWrite(file, v14)
        assertEquals(FolderSort.NAME_ASC, LibraryPreferencesFile(file).read().folderSortFor(null))

        val single = LibraryPreferences(folders = listOf(NoteFolder(c, "Only")), folderSorts = mapOf(c to FolderSort.NAME_DESC))
        assertTrue(single.removedFolder(c).folderSorts.isEmpty())
    }

    @Test fun movingFolderToParentPreservesChildrenNotesAndRejectsCycles() {
        val a = UUID.randomUUID().toString(); val b = UUID.randomUUID().toString(); val c = UUID.randomUUID().toString()
        val note = UUID.randomUUID().toString()
        val initial = LibraryPreferences(
            folders = listOf(NoteFolder(a, "Root Child"), NoteFolder(b, "Nested", a), NoteFolder(c, "Deep", b)),
            locations = mapOf(note to c),
            folderSorts = mapOf("" to FolderSort.MANUAL),
        )
        assertEquals(initial, initial.movedFolder(b, a))
        val promoted = initial.movedFolder(b, null)
        assertEquals(listOf(a, b), promoted.foldersIn(null).map { it.id })
        assertTrue(promoted.foldersIn(a).isEmpty())
        assertEquals(listOf(c), promoted.foldersIn(b).map { it.id })
        assertEquals(c, promoted.locations[note])
        assertEquals("Nested / Deep", promoted.path(c))

        assertThrows(IllegalArgumentException::class.java) { initial.movedFolder(a, a) }
        assertThrows(IllegalArgumentException::class.java) { initial.movedFolder(a, c) }
        assertThrows(IllegalArgumentException::class.java) { initial.movedFolder(UUID.randomUUID().toString(), null) }
        assertThrows(IllegalArgumentException::class.java) { initial.movedFolder(b, UUID.randomUUID().toString()) }
    }

}
