package io.github.techynature.nestsync

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.RepositoryState
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.SystemReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Runs real syncs between two clones of a local "server" repo. */
class GitEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val me = Identity("Tester", "tester@example.com")
    private val noCreds: (String) -> HostCredential? = { null }

    private fun setup(): Triple<File, File, File> {
        val server = tmp.newFolder("server.git")
        Git.init().setBare(true).setDirectory(server).setInitialBranch("main").call().close()
        // Seed the server with one commit.
        val seed = tmp.newFolder("seed")
        Git.init().setDirectory(seed).setInitialBranch("main").call().use { g ->
            File(seed, "story.tw").writeText("line one\nline two\n")
            g.add().addFilepattern(".").call()
            g.commit().setMessage("seed").setAuthor("s", "s@x").setCommitter("s", "s@x").call()
            g.push().setRemote(server.path).add("main").call()
        }
        val a = tmp.newFolder("a")
        val b = tmp.newFolder("b")
        Git.cloneRepository().setURI(server.path).setDirectory(a).call().close()
        Git.cloneRepository().setURI(server.path).setDirectory(b).call().close()
        return Triple(server, a, b)
    }

    private fun sync(dir: File) = GitEngine.sync(dir, noCreds, me)

    @Test
    fun nothingToDo() {
        val (_, a, _) = setup()
        val r = sync(a)
        assertTrue(r.details.toString(), r.ok)
        assertEquals("Up to date", r.title)
    }

    @Test
    fun pushThenPull() {
        val (_, a, b) = setup()
        File(a, "chapter2.tw").writeText("new passage\n")
        val ra = sync(a)
        assertTrue(ra.details.toString(), ra.ok)
        assertEquals("Synced", ra.title)

        val rb = sync(b)
        assertTrue(rb.details.toString(), rb.ok)
        assertTrue(File(b, "chapter2.tw").exists())
    }

    @Test
    fun bothSidesChangeDifferentFiles() {
        val (_, a, b) = setup()
        File(a, "a.tw").writeText("from a\n")
        File(b, "b.tw").writeText("from b\n")
        assertTrue(sync(a).ok)
        val rb = sync(b)
        assertTrue(rb.details.toString(), rb.ok)
        assertTrue(File(b, "a.tw").exists())
        // A gets B's file too.
        assertTrue(sync(a).ok)
        assertTrue(File(a, "b.tw").exists())
    }

    @Test
    fun deletionsArePushed() {
        val (_, a, b) = setup()
        File(a, "story.tw").delete()
        assertTrue(sync(a).ok)
        assertTrue(sync(b).ok)
        assertFalse(File(b, "story.tw").exists())
    }

    @Test
    fun conflictIsReportedAndRolledBack() {
        val (_, a, b) = setup()
        File(a, "story.tw").writeText("line one\nA's version\n")
        File(b, "story.tw").writeText("line one\nB's version\n")
        assertTrue(sync(a).ok)
        val rb = sync(b)
        assertFalse(rb.ok)
        assertTrue(rb.title, rb.title.contains("Conflict"))
        Git.open(b).use { g ->
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
            assertTrue(g.status().call().isClean)
        }
        // B's own words are still there, committed locally.
        assertTrue(File(b, "story.tw").readText().contains("B's version"))
    }

    /** A and B both edit story.tw; A also adds a new file. Returns (a, b) after B's sync stopped. */
    private fun stuckOnConflict(): Pair<File, File> {
        val (_, a, b) = setup()
        File(a, "story.tw").writeText("line one\nA's version\n")
        File(a, "mods/new.mod").apply { parentFile.mkdirs() }.writeText("new mod\n")
        assertTrue(sync(a).ok)
        File(b, "story.tw").writeText("line one\nB's version\n")
        File(b, "notes.txt").writeText("B's other edit\n")
        val first = sync(b)
        assertEquals(GitEngine.CONFLICT_TITLE, first.title)
        return a to b
    }

    @Test
    fun conflictKeepsBlockingUntilSettled() {
        val (_, b) = stuckOnConflict()
        // Syncing again the old way still can't bring the new file down.
        val again = sync(b)
        assertEquals(GitEngine.CONFLICT_TITLE, again.title)
        assertFalse(File(b, "mods/new.mod").exists())
    }

    @Test
    fun useServerCopyBringsEverythingDown() {
        val (a, b) = stuckOnConflict()
        val r = GitEngine.sync(b, noCreds, me, onConflict = ConflictChoice.USE_SERVER)
        assertTrue(r.details.toString(), r.ok)
        // The server's changes came down, including the file that didn't clash.
        assertEquals("line one\nA's version\n", File(b, "story.tw").readText())
        assertTrue(File(b, "mods/new.mod").exists())
        // B's copy was saved beside the repo, and B's other edit was still uploaded.
        val backups = File(b.parentFile, "NestSync backups/${b.name}")
        val saved = backups.walkTopDown().first { it.name == "story.tw" }
        assertTrue(saved.readText().contains("B's version"))
        Git.open(b).use { g ->
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
            assertTrue(g.status().call().isClean)
        }
        assertTrue(sync(a).ok)
        assertTrue(File(a, "notes.txt").exists())
        assertEquals("line one\nA's version\n", File(a, "story.tw").readText())
    }

    @Test
    fun keepMineUploadsThisDevicesCopy() {
        val (a, b) = stuckOnConflict()
        val r = GitEngine.sync(b, noCreds, me, onConflict = ConflictChoice.KEEP_MINE)
        assertTrue(r.details.toString(), r.ok)
        assertEquals("line one\nB's version\n", File(b, "story.tw").readText())
        assertTrue(File(b, "mods/new.mod").exists())
        assertTrue(sync(a).ok)
        assertEquals("line one\nB's version\n", File(a, "story.tw").readText())
    }

    @Test
    fun useServerCopyWhenServerDeletedTheFile() {
        val (_, a, b) = setup()
        File(a, "story.tw").delete()
        assertTrue(sync(a).ok)
        File(b, "story.tw").writeText("line one\nB's version\n")
        assertEquals(GitEngine.CONFLICT_TITLE, sync(b).title)
        val r = GitEngine.sync(b, noCreds, me, onConflict = ConflictChoice.USE_SERVER)
        assertTrue(r.details.toString(), r.ok)
        assertFalse(File(b, "story.tw").exists())
        Git.open(b).use { g -> assertTrue(g.status().call().isClean) }
    }

    @Test
    fun severalLocalCommitsWithConflicts() {
        val (_, a, b) = setup()
        File(a, "story.tw").writeText("line one\nA's version\n")
        assertTrue(sync(a).ok)
        // Two earlier local commits on B that never got pushed.
        File(b, "story.tw").writeText("line one\nB first\n")
        assertEquals(GitEngine.CONFLICT_TITLE, sync(b).title)
        File(b, "story.tw").writeText("line one\nB second\n")
        assertEquals(GitEngine.CONFLICT_TITLE, sync(b).title)
        val r = GitEngine.sync(b, noCreds, me, onConflict = ConflictChoice.USE_SERVER)
        assertTrue(r.details.toString(), r.ok)
        assertEquals("line one\nA's version\n", File(b, "story.tw").readText())
        Git.open(b).use { g ->
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
            assertEquals(0, GitEngine.unpushedCount(g))
        }
    }

    // ---------- choosing per file, and every kind of clash ----------

    /** Runs the real git command line, the way Termux would. */
    private fun cli(dir: File, vararg args: String): String {
        val pb = ProcessBuilder(
            listOf("git", "-c", "user.name=Termux", "-c", "user.email=t@x", "-c", "core.editor=true") + args,
        ).directory(dir).redirectErrorStream(true)
        pb.environment()["GIT_EDITOR"] = "true"
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    private fun sync(dir: File, choices: Map<String, ConflictChoice>) =
        GitEngine.sync(dir, noCreds, me, choices = choices)

    /** A deletes nothing but edits both files; B edits one and deletes the other. */
    private fun twoClashes(): Pair<File, File> {
        val (_, a, b) = setup()
        File(a, "notes.txt").writeText("seeded by a\n")
        assertTrue(sync(a).ok)
        assertTrue(sync(b).ok)
        File(a, "story.tw").writeText("line one\nA's version\n")
        File(a, "notes.txt").writeText("A changed the notes\n")
        assertTrue(sync(a).ok)
        File(b, "story.tw").writeText("line one\nB's version\n")
        File(b, "notes.txt").delete()
        return a to b
    }

    @Test
    fun clashesAreListedWithTheirKind() {
        val (_, b) = twoClashes()
        val r = sync(b)
        assertEquals(GitEngine.CONFLICT_TITLE, r.title)
        assertEquals(
            listOf(Clash("notes.txt", ClashKind.MINE_DELETED), Clash("story.tw", ClashKind.BOTH_CHANGED)),
            r.clashes.sortedBy { it.path },
        )
        assertTrue(r.details.toString(), r.details.any { "Deleted on your phone" in it })
        Git.open(b).use { g -> assertEquals(RepositoryState.SAFE, g.repository.repositoryState) }
    }

    @Test
    fun eachFileGetsItsOwnChoice() {
        val (a, b) = twoClashes()
        assertEquals(GitEngine.CONFLICT_TITLE, sync(b).title)
        val r = sync(b, mapOf("story.tw" to ConflictChoice.KEEP_MINE, "notes.txt" to ConflictChoice.USE_SERVER))
        assertTrue(r.details.toString(), r.ok)
        assertEquals("line one\nB's version\n", File(b, "story.tw").readText())
        // The server's copy of the file B deleted came back.
        assertEquals("A changed the notes\n", File(b, "notes.txt").readText())
        assertTrue(sync(a).ok)
        assertEquals("line one\nB's version\n", File(a, "story.tw").readText())
        assertTrue(File(a, "notes.txt").exists())
    }

    @Test
    fun keepMineDeletesTheFileThisDeviceDeleted() {
        val (a, b) = twoClashes()
        val r = sync(b, mapOf("story.tw" to ConflictChoice.USE_SERVER, "notes.txt" to ConflictChoice.KEEP_MINE))
        assertTrue(r.details.toString(), r.ok)
        assertFalse(File(b, "notes.txt").exists())
        assertTrue(sync(a).ok)
        assertFalse(File(a, "notes.txt").exists())
        assertEquals("line one\nA's version\n", File(a, "story.tw").readText())
    }

    @Test
    fun aFileWithNoChoiceStopsEverythingAndNothingIsLeftBehind() {
        val (_, b) = twoClashes()
        val r = sync(b, mapOf("story.tw" to ConflictChoice.USE_SERVER))
        assertEquals(GitEngine.CONFLICT_TITLE, r.title)
        assertEquals(setOf("story.tw", "notes.txt"), r.clashes.map { it.path }.toSet())
        Git.open(b).use { g ->
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
            assertTrue(g.status().call().isClean)
        }
        assertTrue(File(b, "story.tw").readText().contains("B's version"))
        assertFalse(File(b.parentFile, "NestSync backups/${b.name}").exists())
    }

    @Test
    fun bothAddedTheSameNewFile() {
        val (_, a, b) = setup()
        File(a, "new.tw").writeText("from a\n")
        assertTrue(sync(a).ok)
        File(b, "new.tw").writeText("from b\n")
        val r = sync(b)
        assertEquals(listOf(Clash("new.tw", ClashKind.BOTH_ADDED)), r.clashes)
        assertTrue(sync(b, mapOf("new.tw" to ConflictChoice.KEEP_MINE)).ok)
        assertEquals("from b\n", File(b, "new.tw").readText())
    }

    @Test
    fun laterCommitClashesAreAllListed() {
        val (_, a, b) = setup()
        File(a, "notes.txt").writeText("n\n")
        assertTrue(sync(a).ok)
        assertTrue(sync(b).ok)
        File(a, "story.tw").writeText("line one\nA\n")
        File(a, "notes.txt").writeText("A notes\n")
        assertTrue(sync(a).ok)
        // Two local commits on B, each clashing on a different file.
        File(b, "story.tw").writeText("line one\nB\n")
        assertEquals(GitEngine.CONFLICT_TITLE, sync(b).title)
        File(b, "notes.txt").writeText("B notes\n")
        val first = sync(b, mapOf("story.tw" to ConflictChoice.KEEP_MINE))
        assertEquals(GitEngine.CONFLICT_TITLE, first.title)
        assertEquals(setOf("story.tw", "notes.txt"), first.clashes.map { it.path }.toSet())
        val r = sync(b, mapOf("story.tw" to ConflictChoice.KEEP_MINE, "notes.txt" to ConflictChoice.USE_SERVER))
        assertTrue(r.details.toString(), r.ok)
        assertEquals("line one\nB\n", File(b, "story.tw").readText())
        assertEquals("A notes\n", File(b, "notes.txt").readText())
    }

    // ---------- a pull left half-done in Termux ----------

    /** The exact case from the phone: B deleted a file, the server changed it, and git pull --rebase stopped. */
    private fun termuxRebaseStopped(): Pair<File, File> {
        val (_, a, b) = setup()
        File(a, "mod.js").writeText("v1\n")
        assertTrue(sync(a).ok)
        assertTrue(sync(b).ok)
        File(a, "mod.js").writeText("v2 from the server\n")
        assertTrue(sync(a).ok)
        File(b, "mod.js").delete()
        File(b, "other.txt").writeText("B's other edit\n")
        cli(b, "add", "-A")
        cli(b, "commit", "-m", "Sync from phone")
        val out = cli(b, "pull", "--rebase")
        assertTrue(out, "CONFLICT" in out)
        Git.open(b).use { g -> assertTrue(g.repository.repositoryState.isRebasing) }
        return a to b
    }

    @Test
    fun halfDoneRebaseIsShownWithItsClashes() {
        val (_, b) = termuxRebaseStopped()
        val info = GitEngine.inspect(b)
        assertTrue(info.halfDone)
        assertEquals("main", info.branch)
        assertEquals(listOf(Clash("mod.js", ClashKind.MINE_DELETED)), info.clashes)
        // A plain sync lists the clash and leaves the half-done pull alone.
        val r = sync(b)
        assertEquals(GitEngine.CONFLICT_TITLE, r.title)
        assertEquals(listOf(Clash("mod.js", ClashKind.MINE_DELETED)), r.clashes)
        Git.open(b).use { g -> assertTrue(g.repository.repositoryState.isRebasing) }
    }

    @Test
    fun halfDoneRebaseFinishesWithServersCopy() {
        val (a, b) = termuxRebaseStopped()
        val r = sync(b, mapOf("mod.js" to ConflictChoice.USE_SERVER))
        assertTrue(r.details.toString(), r.ok)
        assertEquals("v2 from the server\n", File(b, "mod.js").readText())
        Git.open(b).use { g ->
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
            assertEquals("main", g.repository.branch)
            assertTrue(g.status().call().isClean)
            assertEquals(0, GitEngine.unpushedCount(g))
        }
        assertTrue(sync(a).ok)
        assertEquals("B's other edit\n", File(a, "other.txt").readText())
        assertEquals("v2 from the server\n", File(a, "mod.js").readText())
    }

    @Test
    fun halfDoneRebaseFinishesKeepingTheDeletion() {
        val (a, b) = termuxRebaseStopped()
        val r = sync(b, mapOf("mod.js" to ConflictChoice.KEEP_MINE))
        assertTrue(r.details.toString(), r.ok)
        assertFalse(File(b, "mod.js").exists())
        assertTrue(sync(a).ok)
        assertFalse(File(a, "mod.js").exists())
    }

    @Test
    fun halfDoneRebaseAlreadySettledInTermuxJustFinishes() {
        val (a, b) = termuxRebaseStopped()
        cli(b, "add", "mod.js")
        val r = sync(b)
        assertTrue(r.details.toString(), r.ok)
        Git.open(b).use { g -> assertEquals(RepositoryState.SAFE, g.repository.repositoryState) }
        assertTrue(sync(a).ok)
        assertEquals("v2 from the server\n", File(a, "mod.js").readText())
        assertTrue(File(a, "other.txt").exists())
    }

    @Test
    fun halfDoneMergeFinishesWithTheChoice() {
        val (_, a, b) = setup()
        File(a, "story.tw").writeText("line one\nA's version\n")
        assertTrue(sync(a).ok)
        File(b, "story.tw").writeText("line one\nB's version\n")
        cli(b, "commit", "-am", "B edit")
        val out = cli(b, "pull", "--no-rebase")
        assertTrue(out, "CONFLICT" in out)
        assertEquals(listOf(Clash("story.tw", ClashKind.BOTH_CHANGED)), GitEngine.inspect(b).clashes)
        val r = sync(b, mapOf("story.tw" to ConflictChoice.KEEP_MINE))
        assertTrue(r.details.toString(), r.ok)
        assertEquals("line one\nB's version\n", File(b, "story.tw").readText())
        assertTrue(sync(a).ok)
        assertEquals("line one\nB's version\n", File(a, "story.tw").readText())
    }

    @Test
    fun unpushedCommitsAreCounted() {
        val (_, a, _) = setup()
        File(a, "new.tw").writeText("x\n")
        Git.open(a).use { g ->
            g.add().addFilepattern(".").call()
            g.commit().setMessage("local").setAuthor("t", "t@x").setCommitter("t", "t@x").call()
        }
        assertEquals(1, GitEngine.inspect(a).unpushed)
        assertEquals(0, GitEngine.inspect(a).changedFiles)
        val r = sync(a)
        assertTrue(r.details.toString(), r.ok)
        assertTrue(r.details.toString(), r.details.any { "waiting to upload" in it })
        assertEquals(0, GitEngine.inspect(a).unpushed)
    }

    @Test
    fun pushPermissionErrorIsExplained() {
        val msg = GitEngine.friendly(
            org.eclipse.jgit.api.errors.TransportException(
                "https://github.com/x/y.git: git-receive-pack not permitted on 'https://github.com/x/y.git/'",
            ),
        )
        assertTrue(msg, msg.contains("WRITE access"))
    }

    // ---------- leftover locks and files that can't be added ----------

    @Test
    fun leftoverIndexLockIsClearedAndSyncGoesOn() {
        val (_, a, b) = setup()
        File(a, "mine.tw").writeText("kept\n")
        val lock = File(a, ".git/index.lock")
        lock.writeText("half-written index")
        lock.setLastModified(System.currentTimeMillis() - GitEngine.STALE_LOCK_MS - 60_000)

        val r = sync(a)
        assertTrue(r.details.toString(), r.ok)
        assertEquals("Synced", r.title)
        assertFalse(lock.exists())
        assertTrue(r.details.toString(), r.details.any { "leftover git lock" in it })
        assertTrue(sync(b).ok)
        assertEquals("kept\n", File(b, "mine.tw").readText())
    }

    @Test
    fun freshIndexLockStopsWithoutTouchingAnything() {
        val (_, a, _) = setup()
        File(a, "mine.tw").writeText("kept\n")
        val lock = File(a, ".git/index.lock")
        lock.writeText("git is writing this right now")

        val r = sync(a)
        assertFalse(r.ok)
        assertEquals("git is busy in this repo", r.title)
        assertTrue(lock.exists())
        assertEquals("kept\n", File(a, "mine.tw").readText())
        Git.open(a).use { g -> assertTrue(g.status().call().untracked.contains("mine.tw")) }
    }

    @Test
    fun lockedAddIsExplained() {
        val (_, a, _) = setup()
        File(a, "mine.tw").writeText("x\n")
        File(a, ".git/index.lock").writeText("")
        val e = Git.open(a).use { g ->
            try {
                g.add().addFilepattern(".").call(); null
            } catch (ex: Exception) {
                ex
            }
        }
        assertTrue("JGit should refuse to add while the index is locked", e != null)
        val msg = GitEngine.friendly(e!!)
        assertTrue(msg, msg.contains("locked"))
    }

    @Test
    fun unreadableFileIsNamedAndNothingIsCommitted() {
        val (_, a, _) = setup()
        val bad = File(a, "locked-away.tw").apply { writeText("secret\n") }
        File(a, "fine.tw").writeText("fine\n")
        // Root can read anything, so this only runs as a normal user (as on CI).
        org.junit.Assume.assumeTrue(bad.setReadable(false, false) && !bad.canRead())
        try {
            val before = Git.open(a).use { it.repository.resolve("HEAD") }
            val r = sync(a)
            assertFalse(r.ok)
            assertEquals("Couldn't add 1 file(s)", r.title)
            assertTrue(r.details.toString(), r.details.any { it.startsWith("• locked-away.tw:") })
            assertEquals(before, Git.open(a).use { it.repository.resolve("HEAD") })
            assertEquals("fine\n", File(a, "fine.tw").readText())
        } finally {
            bad.setReadable(true, false)
        }
    }

    @After
    fun resetBigFileLimit() {
        GitEngine.bigFileLimit = 100L * 1024 * 1024
        org.eclipse.jgit.storage.file.WindowCacheConfig().install()
    }

    @Test
    fun bigNewFileIsRefusedBeforeCommitting() {
        val (_, a, _) = setup()
        GitEngine.bigFileLimit = 1024 * 1024
        File(a, "game.apk").writeBytes(ByteArray(2 * 1024 * 1024) { it.toByte() })
        File(a, "fine.tw").writeText("fine\n")
        val before = Git.open(a).use { it.repository.resolve("HEAD") }

        val r = sync(a)
        assertFalse(r.ok)
        assertEquals("File too big to sync", r.title)
        assertTrue(r.details.toString(), r.details.any { it.startsWith("• game.apk (2 MB)") })
        assertEquals(before, Git.open(a).use { it.repository.resolve("HEAD") })
        assertTrue(File(a, "game.apk").exists())
    }

    @Test
    fun bigFileInWaitingCommitStopsBeforeThePull() {
        val (_, a, b) = setup()
        File(b, "server.tw").writeText("new on server\n")
        assertTrue(sync(b).ok)
        GitEngine.bigFileLimit = 1024 * 1024
        Git.open(a).use { g ->
            File(a, "build.zip").writeBytes(ByteArray(2 * 1024 * 1024) { (it * 7).toByte() })
            g.add().addFilepattern(".").call()
            g.commit().setMessage("from Termux").setAuthor("t", "t@x").setCommitter("t", "t@x").call()
        }
        val before = Git.open(a).use { it.repository.resolve("HEAD") }

        val r = sync(a)
        assertFalse(r.ok)
        assertEquals("Big file waiting to upload", r.title)
        assertTrue(r.details.toString(), r.details.any { it.startsWith("• build.zip") })
        assertTrue(r.details.toString(), r.details.any { "from Termux" in it })
        Git.open(a).use { g ->
            assertEquals(before, g.repository.resolve("HEAD"))
            assertEquals(RepositoryState.SAFE, g.repository.repositoryState)
        }
        assertFalse(File(a, "server.tw").exists())
    }

    @Test
    fun inMemoryLimitFollowsTheMemory() {
        GitEngine.useInMemoryObjects(256L * 1024 * 1024)
        assertEquals(64L * 1024 * 1024, GitEngine.bigFileLimit)
        GitEngine.useInMemoryObjects(8L * 1024 * 1024 * 1024)
        assertEquals(100L * 1024 * 1024, GitEngine.bigFileLimit)
        // Files under the limit still sync, read from memory.
        val (_, a, b) = setup()
        GitEngine.useInMemoryObjects(256L * 1024 * 1024)
        File(a, "medium.bin").writeBytes(ByteArray(3 * 1024 * 1024) { (it * 3).toByte() })
        assertTrue(sync(a).ok)
        assertTrue(sync(b).ok)
        assertEquals(3 * 1024 * 1024L, File(b, "medium.bin").length())
    }

    @Test
    fun inflaterClosedIsExplained() {
        val msg = GitEngine.friendly(NullPointerException("Inflater has been closed"))
        assertTrue(msg, msg.contains("too big"))
    }

    @Test
    fun unknownErrorsShowTheirCause() {
        val e = org.eclipse.jgit.api.errors.JGitInternalException(
            "Exception caught during execution of add command",
            java.io.IOException("Short read of block."),
        )
        val lines = GitEngine.explain(e)
        assertEquals("JGitInternalException: Exception caught during execution of add command", lines.first())
        assertTrue(lines.toString(), lines.contains("Caused by: IOException: Short read of block."))
        assertEquals("IOException: Short read of block.", GitEngine.rootCause(e))
    }

    @Test
    fun sshUrlsAreConverted() {
        assertTrue(GitEngine.isSsh("git@github.com:Techy-Nature/NestSync.git"))
        assertEquals(
            "https://github.com/Techy-Nature/NestSync.git",
            GitEngine.sshToHttps("git@github.com:Techy-Nature/NestSync.git"),
        )
        assertEquals("https://git.gay/me/story.git", GitEngine.sshToHttps("ssh://git@git.gay/me/story.git"))
        assertFalse(GitEngine.isSsh("https://git.gay/me/story.git"))
        assertEquals("git.gay", GitEngine.hostOf("https://git.gay/me/story.git"))
    }

    // ---------- global git settings on a computer ----------

    /** Pretends ~/.gitconfig is [file], so the test doesn't depend on the machine running it. */
    private class FakeHomeReader(private val file: File) : SystemReader() {
        private val base = SystemReader.getInstance()
        override fun getHostname(): String = base.hostname
        override fun getenv(variable: String?): String? = base.getenv(variable)
        override fun getProperty(key: String?): String? = base.getProperty(key)
        override fun getCurrentTime(): Long = base.currentTime
        override fun getTimezone(`when`: Long): Int = base.getTimezone(`when`)
        override fun openSystemConfig(parent: Config?, fs: FS?): FileBasedConfig = base.openSystemConfig(parent, fs)
        override fun openJGitConfig(parent: Config?, fs: FS?): FileBasedConfig = base.openJGitConfig(parent, fs)
        override fun openUserConfig(parent: Config?, fs: FS?): FileBasedConfig = FileBasedConfig(parent, file, fs)
    }

    @After
    fun resetGitSettings() {
        SystemReader.setInstance(null)
    }

    @Test
    fun sshSigningInGlobalSettingsDoesNotBreakSync() {
        val (_, a, _) = setup()
        val globalConfig = tmp.newFile("gitconfig")
        val original = """
            [user]
            	name = Global Name
            	email = global@example.com
            [gpg]
            	format = ssh
            [commit]
            	gpgsign = true
        """.trimIndent() + "\n"
        globalConfig.writeText(original)

        // Without the fix, JGit can't read gpg.format = ssh and the sync fails.
        SystemReader.setInstance(FakeHomeReader(globalConfig))
        File(a, "one.tw").writeText("1\n")
        val before = sync(a)
        assertFalse(before.ok)
        assertTrue(before.details.toString(), before.details.any { "signed commits" in it })

        // With it, the sync works, and the commit uses the global name.
        SystemReader.setInstance(CommitSigning.IgnoreSigningReader(FakeHomeReader(globalConfig)))
        val after = GitEngine.sync(a, noCreds, me)
        assertTrue(after.details.toString(), after.ok)
        Git.open(a).use { g ->
            assertEquals("Global Name", g.log().setMaxCount(1).call().first().authorIdent.name)
        }
        // And the real settings file is untouched.
        assertEquals(original, globalConfig.readText())
    }
}
