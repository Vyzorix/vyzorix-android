package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import org.json.JSONObject

/**
 * Metadata for one path: type, size, time, mode, owner, and the mount it lives on.
 *
 * This is the `ls -Z` and `mount` the agent never had. The exec rules that decide whether
 * a binary can run are properties of the mount (`noexec`, `nosuid`) and of the file mode,
 * and both are reported here. SELinux *file* labels are not exposed to an app — only the
 * process context is readable — so that is stated rather than guessed at.
 *
 * No file content is returned.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object FsMetaApi : ApiHandler {
    const val NAME = "fs_meta"

    private val ACTIONS = listOf("stat", "list")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "stat")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)
        val path = Args.text(call, "path")
        if (path.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "path is required")
        }

        if (action == "list") return list(path, call)

        val file = File(path)
        val result =
            JSONObject()
                .put("path", path)
                .put("exists", file.exists())
                .put("readable", file.canRead())
                .put("writable", file.canWrite())
                .put("executable", file.canExecute())

        if (!file.exists()) return ApiOutcome.ok(result.put("result", "absent"))

        result
            .put("result", "ok")
            .put("directory", file.isDirectory)
            .put("file", file.isFile)
            .put("bytes", if (file.isFile) file.length() else 0L)
            .put("modifiedAt", file.lastModified())
            .put("mode", mode(file))
            .put("owner", owner(file))
            .put("mount", mountFor(file.absolutePath))
            .put("selinuxProcessContext", read("/proc/self/attr/current"))
            .put(
                "selinuxFileContext",
                "not exposed to apps; only the process context is readable",
            )

        return ApiOutcome.ok(result)
    }

    /** A bounded directory listing with per-entry metadata; no content, no recursion. */
    private fun list(
        path: String,
        call: ApiCall,
    ): ApiOutcome {
        val dir = File(path)
        if (!dir.isDirectory) {
            return ApiOutcome.ok(
                JSONObject().put("result", "not_a_directory").put("path", path),
            )
        }

        val limit = Args.int(call, "limit", DEFAULT_PAGE).coerceIn(1, MAX_PAGE)
        val listing = runCatching { dir.listFiles() }
        val files = listing.getOrNull()?.sortedBy { it.name }

        // `listFiles()` returns null both for "empty" and for "this uid may not read it".
        // Reporting the second as an empty success is the exact failure the tier rules
        // exist to prevent, so the two are separated here.
        if (files == null) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "refused")
                    .put("path", path)
                    .put("readable", dir.canRead())
                    .put("executable", dir.canExecute())
                    .put("detail", "the directory cannot be listed by this uid")
                    .put(
                        "error",
                        listing.exceptionOrNull()?.let { it.javaClass.simpleName }
                            ?: JSONObject.NULL,
                    ),
            )
        }

        val entries = org.json.JSONArray()

        for (file in files.take(limit)) {
            entries.put(
                JSONObject()
                    .put("name", file.name)
                    .put("directory", file.isDirectory)
                    .put("bytes", if (file.isFile) file.length() else 0L)
                    .put("modifiedAt", file.lastModified())
                    .put("mode", mode(file))
                    .put("readable", file.canRead())
                    .put("executable", file.canExecute()),
            )
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "list")
                .put("path", path)
                .put("entries", entries)
                .put("count", entries.length())
                .put("truncated", files.size > limit),
        )
    }

    /** The POSIX mode as `rwxr-xr-x`, or null when the filesystem has no POSIX attributes. */
    private fun mode(file: File): String? =
        runCatching {
            val granted = Files.getPosixFilePermissions(file.toPath())
            val order =
                listOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_WRITE,
                    PosixFilePermission.OTHERS_EXECUTE,
                )
            val letters = listOf('r', 'w', 'x', 'r', 'w', 'x', 'r', 'w', 'x')

            order
                .mapIndexed { index, permission ->
                    if (permission in granted) letters[index] else '-'
                }.joinToString("")
        }.getOrNull()

    private fun owner(file: File): String? =
        runCatching {
            val attributes = Files.readAttributes(file.toPath(), PosixFileAttributes::class.java)
            "${attributes.owner().name}:${attributes.group().name}"
        }.getOrNull()

    /** The mount point and the exec-related flags of the filesystem holding [path]. */
    private fun mountFor(path: String): JSONObject {
        val best =
            runCatching { File("/proc/self/mountinfo").readLines() }
                .getOrDefault(emptyList())
                .mapNotNull { line ->
                    val fields = line.split(' ')
                    val dash = fields.indexOf("-")
                    if (fields.size < MOUNTINFO_MIN_FIELDS || dash < 0) return@mapNotNull null

                    val mountPoint = fields[MOUNTINFO_MOUNT_POINT]
                    val options =
                        fields[MOUNTINFO_OPTIONS].split(',') +
                            fields.drop(dash + SEPARATOR_FIELDS).flatMap { it.split(',') }

                    Triple(mountPoint, fields[dash + 1], options)
                }.filter {
                    // The root mount's own prefix test is "/" + "/", which matches
                    // nothing, so it is stated separately; otherwise a path on the root
                    // filesystem reported no mount at all.
                    path == it.first ||
                        it.first == "/" ||
                        path.startsWith(it.first.trimEnd('/') + "/")
                }.maxByOrNull { it.first.length }
                ?: return JSONObject().put("mountPoint", JSONObject.NULL)

        return JSONObject()
            .put("mountPoint", best.first)
            .put("fileSystem", best.second)
            .put("noexec", "noexec" in best.third)
            .put("nosuid", "nosuid" in best.third)
    }

    private fun read(path: String): String =
        runCatching { File(path).readText().trim() }.getOrDefault("")

    private const val DEFAULT_PAGE = 200
    private const val MAX_PAGE = 1000

    /**
     * `/proc/self/mountinfo` field positions: 0 id, 1 parent, 2 major:minor, 3 root,
     * 4 mount point, 5 mount options, 6+ optional fields, then `-` and the superblock.
     */
    private const val MOUNTINFO_MIN_FIELDS = 7
    private const val MOUNTINFO_MOUNT_POINT = 4
    private const val MOUNTINFO_OPTIONS = 5
    private const val SEPARATOR_FIELDS = 3
}
