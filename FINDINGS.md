# FSAF code review findings

Work list from a full read of the `fsaf` library (2026-10-18). Each item has an ID so we can fix
and check them off one at a time. Locations are given as class/function/property names (all in
the `fsaf` module) rather than line numbers, so they stay valid as the code changes.

Severity: **High** = crash or data loss in normal use · **Medium** = wrong result in plausible
use · **Low** = edge case, cosmetic or API wart.

Status: `[ ]` open · `[x]` fixed · `[-]` won't fix

---

## 1. Threading and the global lock

**Answer to "can SAF be used from multiple threads?": yes.** `ContentResolver` is thread-safe, and
DocumentsProvider calls are ordinary binder calls that the provider handles concurrently.
Nothing in SAF requires serialized access. The `@Synchronized` on every `FileManager` method locks
one object for the whole process, so a slow SAF call (listing a large directory, copying a file)
stalls every other file operation in the app, including cheap `RawFile` ones.

What *does* need protecting is this library's own mutable state, and one real race:

| ID | Sev | Where | Finding |
|----|-----|-------|---------|
| [x] T1 | Medium | `FileManager.managers` | `managers` is a plain `HashMap`. Today only the global lock keeps it safe. Should be a `ConcurrentHashMap` so reads need no lock. |
| [x] T2 | Medium | `DirectoryManager.baseDirList`, `DirectoryManager.registerBaseDir()` | `baseDirList` is a plain `HashMap` that `isBaseDir()` reads on almost every SAF operation. Needs a `ConcurrentHashMap`, and `registerBaseDir` should be atomic (check-conflicts plus put). |
| [x] T3 | High | `ExternalFileManager.create()` | **Check-then-create race:** `create()` looks for each segment, then calls `DocumentsContract.createDocument` if it's missing. When two threads create the same path, both see "missing" and both create it. ExternalStorageProvider then makes `dir (1)` / `file (1).txt` instead of failing, so files end up split across duplicate dirs. **This is the most likely bug the global lock was hiding.** Fix: per-path lock striping in `create()`, plus a check after creation that the returned display name is the one requested (if not, delete it and use the existing entry). |
| [x] T4 | Medium | `RawFileManager.create()` | Same race for raw files: `!exists() && !mkdir()` returns `null` ("could not create") when another thread created the dir between the two calls. Fix: after a failed `mkdir`/`createNewFile`, re-check `isDirectory`/`isFile`. |
| [x] T5 | Medium | `SnapshotFileManager` | *Fixed: every snapshot operation holds that snapshot's own lock.* The snapshot's `FastFileSearchTree` is mutated by `create`/`delete`/`deleteContent` with no synchronization. Needs a lock per snapshot instance, not a global one. |
| [x] T6 | Low | `CachingDocumentFile` | *Fixed: no locks; the cached values are `@Volatile` and only ever filled in, so a race just asks the provider twice for the same value. `delete()` isn't synchronized anymore either. Covered by `ConcurrencyTest` (snapshot operations keep their per-snapshot lock).* Every getter is `@Synchronized`. It's correct, but there's a lock per property read. Once P3 lands these become immutable snapshots and the locks can go. |
| [x] T7 | Low | `CreateLocks`, `ExternalFileManager.create()` | *Fixed: locks are keyed by authority + document ID. `T7_concurrentCreateOfSamePath_throughDifferentTreesOfSameDir_…` failed with a `b (1)` duplicate on opaque IDs before the fix.* `CreateLocks` keys on the parent's URI *string*, but one directory can have several URI forms: the tree form `tree/X` and the tree+document form `tree/X/document/X`. Two threads creating the same child through handles with different forms get different keys and don't exclude each other. Path-ID providers are still covered by the rename detection (T3, layer 2); opaque-ID providers can end up with a `name (1)` duplicate. Fix: key on the parent's document ID (`SAFHelper.documentIdOf`) plus authority instead of the URI string. In practice the forms that differ are the tree part: the same folder reached through two different trees (e.g. the user granted both a folder and its parent). |

**Done (2026-10-18): the global lock is removed.** `FileManager` has no `@Synchronized` methods
anymore. T3 is fixed in two layers:
1. `CreateLocks`: find-or-create of each path segment is atomic under a process-wide striped lock
   keyed by parent + name, so separate `FileManager` instances are covered too.
2. For path-ID providers, a `name (1)` rename by the provider is detected from the returned
   document ID (no extra IPC). If the original name now exists, ours is deleted and theirs is
   used. This covers races with other processes.

Verified by disabling `CreateLocks`: the opaque-ID concurrency tests then fail with `a`, `a (1)`,
`a (2)` duplicates, while path-ID tests still pass thanks to layer 2. `GlobalLockTest` checks that
a 2-second SAF listing doesn't block other calls on the same `FileManager`.

---

## 2. Bugs

| ID | Sev | Where | Finding |
|----|-----|-------|---------|
| [x] B1 | Low | `SAFHelper.ITERATED_FILE_COMPARATOR`, `RawFileManager.RAW_FILES_COMPARATOR` | *Fixed: both comparators are gone. `RawFileManager.listFiles()` partitions into directories and files (one `isDirectory` per file), and the rewritten `findManyFilesInDir()` (B14) does the same.* Both directory-first comparators break the `Comparator` contract: `compare(dirA, dirB) == compare(dirB, dirA) == -1`. In 2,000 randomized sorts (32–2,000 entries) TimSort never threw and always put directories first, so this is **not** a crash in practice (verified 2026-10-18). Directory order within the result is arbitrary, though, and `RAW_FILES_COMPARATOR` calls `File.isDirectory` (a syscall) O(n log n) times. Fix: partition into dirs and files instead of sorting. |
| [x] B2 | High | `RawFileManager.withFileDescriptor()` | **`withFileDescriptor` write modes are swapped:** `Write` opens with `append=false` (truncates), and `WriteTruncate` opens with `append=true` (appends and never truncates). That's the opposite of what the enum docs promise. |
| [x] B3 | High | `ExternalFileManager.getOutputStream()`, `SnapshotFileManager.getOutputStream()` | `openOutputStream(uri)` uses the default mode `"w"`, which some providers don't truncate (a known Android 10+ problem). Overwriting a file with shorter content leaves the old tail behind, corrupting the file. Fix: open with `"wt"`. |
| [x] B4 | High | `SnapshotDocumentFile.exists()`, `ExternalFileManager.toDocumentFile()`, `CachingDocumentFile` | **Stale `exists()`:** every file from `listFiles()`/`findFile()` is backed by a `SnapshotDocumentFile` whose `exists()` is hard-coded to `true`. `listFiles(dir).forEach { delete(it) }`, then `exists(it)`, still returns `true`. `length()`/`lastModified()` are frozen at listing time too, so `getLength()` after a write returns the old size. Same for `CachingDocumentFile` from `fromUri()`: it caches forever, and `delete()` doesn't invalidate the cache. |
| [x] B5 | High | `SnapshotFileManager.deleteContent()` | `deleteContent()` starts with `allSuccess = false` and never sets it to `true`, so it **always returns `false`**. It also deletes each nested child after its parent dir is already gone (SAF dir deletion is recursive), and those calls fail. |
| [x] B6 | Medium | `SnapshotFileManager.delete()` | Deleting a file that isn't in the snapshot (already deleted, never existed) returns `false`, and the `check(removeSegments(...))` can throw `IllegalStateException` depending on tree shape. The other managers return `true` ("already gone"). |
| [x] B7 | Medium | `ExternalFileManager.getParcelFileDescriptor()` | `getParcelFileDescriptor()` opens `root.holder.uri()` and **ignores the file's segments**. For `baseDir.clone(FileSegment("a.txt"))` it opens the base directory, not `a.txt`. |
| [x] B8 | Medium | `ExternalFileManager.withFileDescriptor()` | `withFileDescriptor()`: (a) the error message does `getFileRoot<DocumentFile>()`, but the holder is a `CachingDocumentFile`, so building the message throws `ClassCastException`; (b) `?.use { func(...) } ?: throw` also throws when `func` legitimately returns `null` (the return type is `T?`). |
| [x] B9 | Medium | `ExternalFile.getUri()` | *Fixed: names are encoded with `Uri.encode`, the same way DocumentsContract encodes document IDs. For path-ID providers (tree not at a volume root) `base.clone(segments)` now has exactly the provider's real document URI, so it equals `create(base, segments)` (part of B21). `FileManager.splitDocumentId()`, which parses the full path back into a URI, no longer breaks on `#`.* `getUri()` appends raw segment names to the URI string without encoding. Names containing `#`, `?` or `%` produce a broken URI (`#` starts a fragment), which corrupts `getFullPath()`, `equals`/`hashCode` and snapshot keys. Spaces don't match the provider's `%20` form either. That is likely the real cause of the "SAF crashes on spaces" comment behind `FSAFUtils.BAD_SYMBOLS = " "`. Fix: `Uri.encode(name)`. |
| [x] B10 | Medium | `SAFHelper.findFile()` | `findFile` matches names case-insensitively and takes the first hit. On case-sensitive storage (app-private dirs, some providers), `findFile("foo.txt")` can return `Foo.txt`, so reads and writes go to the wrong file. Fix: prefer an exact match and fall back to a case-insensitive one. |
| [x] B11 | Medium | `SnapshotDocumentFile.canWrite()` | `canWrite()` checks `FLAG_GRANT_READ_URI_PERMISSION` instead of `FLAG_GRANT_WRITE_URI_PERMISSION`. |
| [x] B12 | Medium | `SnapshotFileManager.getOutputStream()` | `getOutputStream()` checks `canRead()` instead of `canWrite()`. |
| [x] B13 | Medium | `SnapshotDocumentFile.length()` | `length()` throws for directories, so `getLength(dir)` on any listed directory crashes. `RawFile` and the non-snapshot path return a number. Should behave the same everywhere. |
| [x] B14 | Low | `SAFHelper.findManyFilesInDir()` | *Fixed: one listing of `dirUri` itself with no selection, filtered by name (case-insensitively), directories first. `B14_findManyFilesInDir_ofNestedDirectory` returned the tree root's `top.txt` before the fix.* `findManyFilesInDir()` (public, unused internally) builds its `IN (...)` clause by joining **names** with `"?,"` instead of emitting `?` placeholders. It only works because providers ignore `selection` (see P1). It also always lists the tree root instead of `dirUri` (the FIXME there). Fix or remove. |
| [x] B15 | Low | `FileChooser.requestCode` | `requestCode` increments forever starting at 10000. `FragmentActivity` rejects request codes above `0xFFFF`, so after about 55k dialogs every chooser throws. Wrap it around. |
| [x] B16 | Low | `FileChooser.forgetSAFTree()` | `forgetSAFTree()` refuses to release the permission if the directory no longer exists, so permissions for deleted dirs leak (Android caps persisted grants at 128–512 per app). Release regardless. |
| [x] B17 | Low | `FileManager.copyDirectoryWithContent()` | The `copyDirectoryWithContent` progress callback gets a 0-based index, so it never reports `total/total`. |
| [x] B18 | Low | `FileManager.copyDirectoryWithContent()` | The "Destination directory does not exist" log prints `sourceDir`'s path. |
| [x] B19 | Low | `ExternalFileManager.create()`, `RawFileManager.create()` | `create(file)` on a file obtained from `fromUri()`/`fromRawFile()` (`FileRoot`, no segments) hits `check(root !is FileRoot)` and throws, even though "create an existing file" should just return it. The check should run after the empty-segments shortcut. |
| [x] B20 | Low | `ExternalFileManager.listFiles()`, `RawFileManager.listFiles()` | *Fixed: `listFiles()` (plain, raw and snapshot) wraps files in `Root.FileRoot`, and `clone()` with segments now throws `IllegalStateException` for a file root (it only checked file-name segments before, so this alone wouldn't have helped). `listFiles()`/`findFile()` of a file return empty/null, like `java.io.File.listFiles()`, for every file (before: empty for listed files, `IllegalStateException` for files from `create()`/`fromRawFile()`). `B20_listedFile_isAFile`.* `listFiles()` wraps files in `Root.DirRoot`, so you can `clone()` a listed *file* and append segments to it without error. |
| [x] B21 | Low | `AbstractFile.equals()` / `hashCode()`, `ExternalFile.getFullPath()` | *Fixed: `equals()`/`hashCode()` of SAF files compare authority + normalized document ID (`ExternalFile.documentKey`) with no IPC. The same document reached through different trees is equal now, and so are the volume-root form (`root:` + `/a`) and the provider's `root:a`. For opaque IDs, `base.clone(segments)` still isn't `equals()` to the resolved file (that can't be known without asking the provider, documented on `documentKey`). `FileManager.areTheSame()` does the full check: it resolves segments only when the IDs alone can't tell (opaque IDs, different starting directories, or names that differ only in case). `EqualityTest` and `VolumeRootTreeTest.B21_…` failed on the old code.* For SAF files, equality compares URI strings, and the same file has different strings depending on how it was reached: `baseDir.clone(segments)` gives `<root doc uri>%2Fa%2Fb.txt`, while `create()`/`findFile()` give the provider's real document URI (`root%3Aa%2Fb.txt`, or `doc42` for opaque-ID providers). So `create(base, segs) != base.clone(segs)` and they can't be used as the same map key. Fix: flatten (resolve to the real document URI) before comparing, or document that equality is representation-based. |
| [x] B22 | High | `FileManager.copyDirectoryWithContent()` | Works out each file's relative path by stripping `sourceDir.getFullPath()` off the file's URI string. Listed files carry the provider's real document URIs, so this only works when `sourceDir` happens to have the same string form (see B21). With an unflattened SAF `sourceDir` (`base.clone("src")`), or any opaque-ID provider, nothing gets stripped and the whole URI is recreated as nested junk dirs under the destination, **while the method returns `true`**. Fixing P4 (recursive copy) removes the string logic entirely. |
| [x] B23 | High | `SnapshotFileManager`, `FileManager.createSnapshot()` | *Fixed: the snapshot is now keyed by names relative to its root, and files returned by the snapshot are resolved through a URI→key map.* Snapshot tree keys are URI strings split into segments, and lookups use `file.getFullPath()`. That only matches when the segment form equals the real document URI form: never for opaque-ID providers (Downloads, cloud), and not for path-ID providers when the tree is a **volume root** (`primary:` + `%2Fa` ≠ `primary:a`). In those cases `exists()`/`findFile()` on a snapshot always return false/null. Fix: key the tree by names relative to the snapshot root. |
| [x] B24 | Medium | `FileManager.createSnapshot()`, `FileManager.insertAbstractFileIntoTree()` | The snapshot is built from `dir`'s root holder URI, ignoring its segments. `createSnapshot(baseDir.clone("sub"))` snapshots `baseDir` instead of `sub`. The snapshot root itself was also never inserted into the tree, so `snapshot.exists(root)` was `false` and `snapshot.deleteContent(root)` returned `true` without deleting anything (that's what kept B5's test failing after its first fix). |
| [x] B25 | High | `ExternalFileManager.create()`, `RawFileManager.create()`, `FileManager.create()` | `create(baseDir, segments)` appends `segments` to `baseDir`'s **root** and ignores `baseDir`'s own segments. `create(base.clone("a"), [FileSegment("file.txt")])` creates `base/file.txt` instead of `base/a/file.txt`, on every backend (`FileOperationsTest.B25_*`). It only works by accident when `baseDir` is flattened, e.g. the result of a previous `create()`. |
| [x] B26 | Medium | `BadPathSymbolResolutionStrategy` (removed) | *Removed for the next major version.* Replacing spaces with `_` wasn't needed: with no replacement, names with spaces (leading, trailing, double) work for every operation on every backend (`SpacesInNamesTest`), and the real ExternalStorageProvider looks them up and lists them fine (checked with adb, 2026-10-18). The original breakage was most likely B9 (raw names in URI strings used for lookups), which the lookup and snapshot rewrites no longer depend on. |
| [x] B27 | Medium | `ExternalFileManager.create()`, `ExternalFileManager.createNew()` | *Fixed: for providers in the new `fatFileNameAuthorities` parameter (default: ExternalStorageProvider), `create()`, snapshot `create()` and `copyDirectoryWithContent()` reject names with FAT-invalid characters (since A1: a `FsafException.InvalidFileName` failure; the deprecated nullable functions throw it). The check runs before anything is created, so a rejected path leaves nothing behind. Lookups are unchanged (they just don't find such names). The extension fix-up isn't handled: it depends on the MIME type, which FSAF already derives from the extension. The path-ID test provider now replaces characters like the real one; `InvalidFileNamesTest` failed in 4 places with the check disabled.* **Verified on the real ExternalStorageProvider (2026-10-18, emulator, API 37):** it replaces FAT-invalid characters with `_` when creating a document: `a:b.txt` → `a_b.txt`, `q?.txt` → `q_.txt`, `s*t.txt` → `s_t.txt`, `lt<gt>.txt` → `lt_gt_.txt`, and the same for `\|`, `"` and `\`. So `create(dir, "a:b.txt")` succeeds but produces `a_b.txt`: every later lookup of `a:b.txt` fails, and a second `create()` makes `a_b (1).txt`. It also fixes up extensions that don't match the MIME type: `trailing.dot.` created as `text/plain` became `trailing.dot..txt`. Spaces, `#`, `%`, `&` and `+` are kept as they are. Possible fixes: return the provider's actual name from `create()`, reject such names up front, or apply the same replacement before looking names up (only for providers known to do it). Checked with a throwaway instrumented test that calls the provider directly after `UiAutomation.adoptShellPermissionIdentity(MANAGE_DOCUMENTS)`. |
| [x] B28 | Low | `SAFHelper.childrenUri()` | *Fixed: `childrenUri()` and the new `SAFHelper.childDocumentUri()` build plain (non-tree) URIs when the parent has no tree part, the path-ID fast path works for them too, and new directories under such a parent are wrapped with `DocumentFile.fromSingleUri`. `PlainDocumentUriTest` (list, find, create, delete, snapshot) failed everywhere before.* A directory given as a plain document URI (`content://authority/document/X`, no tree part) is accepted by `fromUri()`, but listing it (and so `findFile()`, `create()` and lookups for opaque IDs) throws `IllegalArgumentException: Invalid URI`, because `childrenUri()` always builds a tree children URI. Plain document URIs for directories are rare (ACTION_OPEN_DOCUMENT returns files), so this is an edge case. Fix: use `DocumentsContract.buildChildDocumentsUri` when the URI has no tree part, or reject such directories in `fromUri()`. |
| [x] B29 | Medium | `FileManager.areTheSame()`, `FileManager.isChildOfDirectory()`, `FileManager.extractSegmentsPathAndStorageId()`, `FileManager.splitDocumentId()` | *Fixed: the experimental helpers are replaced by `util/StorageLocations` and `ExternalFileManager.isInside()`. Raw paths are mapped only when they are on a storage volume (primary storage, also through `/sdcard`, or `/storage/<uuid>`), so internal storage never matches a SAF document. Only ExternalStorageProvider documents are compared with raw files, and its `home:` root maps to primary `Documents`. SAF-vs-SAF children: path-based IDs are compared by path, opaque IDs are asked through `DocumentsContract.findDocumentPath` (API 26+) with a search below the directory as a fallback. `PathComparisonTest` now has 32 cases, all right; the provider answers the opaque case in one call, with no listing.* The "experimental" comparison of raw files with SAF files (and of SAF files with each other in `isChildOfDirectory`) gives wrong answers. `PathComparisonTest` checks 19 cases with known answers (2026-10-18): **internal storage itself works** (raw vs raw in `filesDir`: same file, child, sibling with a common prefix), and internal raw vs ordinary SAF files is correctly "not the same". The 5 wrong answers: (1) an internal raw file is "the same" as a shared-storage file at `primary:data/user/0/<pkg>/files/...`, because a raw path outside external storage is treated as relative to it; (2) raw files on an SD card (`/storage/1234-ABCD/...`) never match their SAF twin (`1234-ABCD:...`), since every raw file is assumed to be on `primary`; (3) the provider authority is ignored, so any provider's `primary:Download/a.txt` matches `/storage/emulated/0/Download/a.txt`; (4, 5) `isChildOfDirectory` is always false for opaque-ID providers, because document IDs without a `:` become both the "storage id" and the "path". The Android 10 FIXME is not a problem: `getExternalStorageDirectory()` is deprecated but still returns `/storage/emulated/0` on API 37, and the external-storage cases work. Fix: only map raw paths under a known volume (`StorageManager.storageVolumes`: `primary` → `/storage/emulated/0`, `<uuid>` → `/storage/<uuid>`), treat anything else (e.g. `filesDir`) as never equal to a SAF file, compare authorities, and for SAF-vs-SAF on opaque providers walk up with `DocumentsContract.findDocumentPath` or `isChildDocument` instead of parsing IDs. |

---

## 3. Performance

The biggest cost in SAF is the number of binder (IPC) round trips. Each one is roughly 0.5–5 ms,
and much more on SD cards or when the provider is busy.

| ID | Impact | Where | Finding |
|----|--------|-------|---------|
| [x] P1 | **Very high** | `SAFHelper.findFile()`, `SAFHelper.findDeepFile()` | **Every path lookup lists entire directories.** `findFile` passes `_display_name = ?` as the `selection`, but `DocumentsProvider.query()` **ignores selection** for child-document queries. That's why the loop re-checks each name. So resolving `base/a/b/c/file.txt` lists `base`, `a`, `b` and `c` in full: 4 IPCs whose cost grows with directory size. In a dir of 5,000 files, *every* `exists()`/`getLength()`/`getInputStream()` on a file inside it transfers 5,000 rows. **Fix:** for providers with path-based document IDs (ExternalStorageProvider: `primary:a/b/c`, which covers almost all real use), build the child document ID directly and do **one** `queryDocument` on it: O(1) per lookup regardless of depth or dir size. Keep the listing fallback for opaque-ID providers. Make the set of path-ID authorities configurable. |
| [x] P2 | High | `ExternalFileManager` (every op) | Path resolution is repeated on every call and sometimes twice within one call: `delete()` = `exists()` (resolve) + `toDocumentFile()` (resolve again); `getInputStream()` = resolve, plus checks that may each cost an IPC. A typical `if (exists(f) && isFile(f)) getInputStream(f)` resolves the full path 3 times. With P1 each resolve is 1 IPC; resolve once per operation. |
| [x] P3 | High | `CachingDocumentFile`, `FileManager.fromUri()`, `FileManager.newBaseDirectoryFile()` | Roots from `fromUri()`/`newBaseDirectoryFile()` are `CachingDocumentFile`s that fetch each property with its **own** IPC (`exists`, `isFile`, `isDirectory`, `isVirtual`, `name`, `length`, …; each `DocumentFile` getter is a separate query). `newBaseDirectoryFile()` alone costs about 4 IPCs plus a `persistedUriPermissions` call. Load all columns in a single query (`SnapshotDocumentFile` already does this for listed files). |
| [x] P4 | High | `FileManager.copyDirectoryWithContent()` | `copyDirectoryWithContent` is O(N × depth × dirSize): it collects everything first (the TODO), then calls `create(destDir, fullRelativePath)` **from the root** for each file, which re-resolves every intermediate directory by listing it. It also calls `listFiles(sourceDir)` just to check emptiness, and `isFile(file)` twice per file. Fix: recursive copy that keeps the created destination dir handle and creates children directly in it (1 create plus 1 stream copy per file). |
| [x] P5 | Medium | `ExternalFileManager.create()` | `create()` does a full directory listing per segment to check existence (P1). With path IDs, try `queryDocument` on the full target first (1 IPC when it already exists), then walk only the missing tail. |
| [x] P6 | Medium | `ExternalFileManager.create()`, `DirectoryManager.isBaseDir(CachingDocumentFile)` | `isBaseDir(CachingDocumentFile)` calls `dir.isDirectory()` (an IPC on non-snapshot holders) on every segment of `create()`, just to decide which children-URI builder to use. That decision can be made from the URI shape (`tree/X` vs `tree/X/document/Y`) with no IPC and no base-dir map lookup. |
| [x] P7 | Medium | `SnapshotDocumentFile.canRead()` / `canWrite()` | *Fixed: `getInputStream()`/`getOutputStream()` (plain and snapshot) open the stream directly and return null when opening throws `FileNotFoundException`, `SecurityException`, `IllegalArgumentException` or `UnsupportedOperationException`. For files without segments the type comes from the root, so there's no query either: reading and writing 200 listed files went from 800 to 400 provider calls and from 225–265 ms to 88–124 ms. `copyDirectoryWithContent()`'s private stream helpers were merged into `copyFileContents()`.* `canRead()`/`canWrite()` call `checkCallingOrSelfUriPermission`, a binder call to system_server, every time, and `getInputStream`/`getOutputStream` call them before opening. Opening the stream already enforces permissions, so drop the pre-check (or cache the result). |
| [x] P8 | Low | `SAFHelper.listFilesFast()` | `listFilesFast` inserts each directory at index 0 of an `ArrayList`: O(n²) for directories with many subdirs. It also reverses their order. Use two lists and concatenate. |
| [x] P9 | Low | `SAFHelper.buildChildrenUri()` | `buildChildrenUri` creates a `DocumentFile` just to read back `.uri`. Use `DocumentsContract.buildDocumentUriUsingTree` directly. |
| [x] P10 | Low | `FileManager.areTheSame()` | *Fixed: files of the same kind are compared by path only (equal paths imply equal names), so there's no IPC: 2 → 0 provider calls for two directories with segments (`P10_areTheSame_ofDifferentPaths_doesNotQuery`).* `areTheSame()` calls `getName()` (possibly an IPC) before the cheap path comparison. Compare paths first. |
| [x] P11 | Low | `FileManager.newBaseDirectoryFile()`, `DirectoryManager.checkBaseDirSafStillHasPermissions()` | *Fixed: a single `checkCallingOrSelfUriPermission(treeUri, READ or WRITE)` instead of fetching every persisted grant. It accepts any grant, not only persisted ones, which also made `newBaseDirectoryFile()` testable: `BaseDirectoryTest` returned null before the fix even with access.* `newBaseDirectoryFile()` calls `persistedUriPermissions` (IPC, returns *all* grants) on every call. Apps call this often, so it should be cached or made cheaper. |

---

## 3a. Are snapshots still worth it?

`SnapshotBenchmarkTest`, 5 folders × 400 files, providers in a separate process (real IPC).
Snapshot = creation + work.

| Workload | IDs | Plain `FileManager` | Snapshot before B23 fix | Snapshot after B23 fix |
|---|---|---|---|---|
| A: 200 lookups by path (`exists` + `getLength` + `getName`) | path | 139–172 ms | 221 ms | **99 ms** (93 + 6) |
| B: list everything, read length + last-modified of all 2,000 files | path | 1,347–2,032 ms | 257 ms | **198 ms** |
| A | opaque | 4,637–6,716 ms | 168 ms, **0/200 correct** | **78 ms**, 200/200 correct |
| B | opaque | 1,216–1,249 ms | 160 ms, **0/2000 correct** | **108 ms**, 2000/2000 correct |

(Plain timings vary between runs on the emulator, so ranges are shown. Call counts are exact.)

- The B23 rewrite also halved snapshot creation (6 calls / 2,005 rows instead of 13 / 4,010): the
  old code listed every directory twice.
- Path-ID providers: building a snapshot now costs about as much as ~100–150 single lookups, so
  snapshots pay off once a few percent of a tree is touched. Plain calls are still the right
  choice for a handful of lookups.
- Workload B is slow without a snapshot partly because of the B4 fix: values from `listFiles()`
  are no longer silently reused, so every `getLength()`/`lastModified()` is a fresh query. A
  snapshot is the explicit "values from this moment" view.
- Opaque-ID providers: snapshots are 15–85× faster, because plain lookups list every directory on
  the path.

Decision: keep snapshots as the explicit tool for bulk work over a tree. Plain `FileManager` stays
always-fresh.

## 3b. Breaking API changes so far (for the next major version's release notes)

- `BadPathSymbolResolutionStrategy` is gone, along with the `badPathSymbolResolutionStrategy`
  parameter of `FileManager`, `ExternalFileManager`, `RawFileManager`, `SnapshotFileManager`,
  `ExternalFile`, `RawFile` and `AbstractFile`. Names are used as given. **Apps that relied on
  the default replacement have files named with `_` instead of spaces on disk.** They'll need to
  keep using the `_` names (or migrate them) after upgrading.
- `create(baseDir, segments)` now creates `baseDir`'s own segments too (B25). `create(baseDir)`
  creates `baseDir` itself.
- New `FileManager` parameter `pathBasedDocumentIdAuthorities` (defaults to
  ExternalStorageProvider).
- `SnapshotFileManager`'s constructor takes the snapshot root and `includeSubDirs` instead of a
  prebuilt `FastFileSearchTree`. `FileManager.createSnapshot()` is unchanged.
- `SAFHelper`, `FSAFUtils`, `FastFileSearchTree` and `FastFileSearchTreeNode` are internal now
  (they were implementation details). `SAFHelper`'s unused helpers (`findDeepFile`,
  `queryDocument`, `findFile`, `findCachingFile`, `findSnapshotFile`, `findManyFilesInDir`,
  `PreloadedInfo`) are gone. The default authority sets moved to
  `FileManager.DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES` and
  `FileManager.DEFAULT_FAT_FILE_NAME_AUTHORITIES` (extend them with `+ "my.authority"`).
- `SnapshotFileManager`'s constructor is internal: snapshots are made with
  `FileManager.createSnapshotOrError()` (the deprecated `createSnapshot()` throws the failure).
- `FileManager` no longer serializes calls (no global lock). Calls from different threads run in
  parallel. Apps that relied on that for their own multi-step sequences (check, then act) need
  their own synchronization.
- **The `Result` API (A1).** Every operation that can fail has a `…OrError()` version returning
  `Result<T>` with an `FsafException` failure. The old nullable/Boolean functions are deprecated
  (removed in the next major version); `ReplaceWith` hints point to the new ones. Custom
  `BaseFileManager` implementations must implement the `…OrError()` functions instead of the old
  ones. `create()` now fails (`NotADirectory`/`NotAFile`; the deprecated `create()` returns null)
  when something on the path is a file or the last segment exists as the other type. It used to
  return that wrong file and silently ignore the remaining segments. The callback of
  `withFileDescriptorOrError()` returns `T` (exceptions it throws are not caught).
- `createOrError()` (plain and snapshot) and `copyDirectoryWithContentOrError()` fail with
  `FsafException.InvalidFileName` (the deprecated `create()`/`copyDirectoryWithContent()` throw it)
  for names containing `" * : < > ? \ |` or control characters when the target is
  ExternalStorageProvider (B27). The provider used to silently create them with `_` instead. The
  list of such providers is the new `FileManager` parameter `fatFileNameAuthorities`.
- `ExternalFile.getFullPath()`/`getUri()` of a file with segments encodes the names (`a b` →
  `a%20b`, B9). Code that compared these strings with raw names, or took names out of them
  (`getSegmentNames()`), gets the encoded form now, the same form resolved files always had.
- `getInputStream()`/`getOutputStream()` of SAF files no longer check `canRead()`/`canWrite()`
  first (P7). They still return null when the file is missing or not accessible, but a document
  without write support is now refused by the provider instead of by FSAF.
- `newBaseDirectoryFile()` accepts any read + write grant on the tree, not only persisted ones
  (P11). `SAFHelper.findManyFilesInDir()` now searches `dirUri` itself instead of the tree root
  (B14).
- `areTheSame()`/`isChildOfDirectory()` between raw files and SAF documents only match
  ExternalStorageProvider documents on a storage volume (B29). Raw files in internal storage are
  never the same as, or inside, a SAF document. `isChildOfDirectory()` now works for opaque-ID
  providers (it may list directories when the provider doesn't support `findDocumentPath`).
- Files returned by `listFiles()` are file handles now (B20): `clone(segments)` on them throws
  `IllegalStateException`, as it already did for file-name segments. `listFiles()`/`findFile()`
  of any file return an empty list/null instead of throwing.
- `equals()`/`hashCode()` of SAF files compare the document (authority + document ID) instead of
  the URI string (B21): the same document reached through different trees is equal now.
  `areTheSame()` of two SAF files may query the provider for opaque-ID providers.
- Behaviour: `exists()`, length, last-modified and permissions of SAF files are always fresh
  (no stale cached values, B4). `copyDirectoryWithContent()` progress counts files and
  directories, and reaches total/total. `findFile()` prefers exact-case matches.

## 3c. API TODOs for the next major version

| ID | Where | TODO |
|----|-------|------|
| [x] A1 | `BaseFileManager`, `FileManager` and all managers | *Done: operations return `Result<T>` with an `FsafException` failure (`NotFound`, `NoPermission`, `InvalidFileName`, `NotADirectory`, `NotAFile`, `Failed`). The new functions are named `…OrError()`: `createOrError`, `deleteOrError`, `deleteContentOrError`, `getInputStreamOrError`, `getOutputStreamOrError`, `getNameOrError`, `flattenSegmentsOrError`, `findFileOrError`, `listFilesOrError`, `getParcelFileDescriptorOrError`, `withFileDescriptorOrError`, and in `FileManager` also `fromUriOrError`, `newBaseDirectoryFileOrError`, `createDirOrError`/`createFileOrError`/`createUnsafeOrError`, `copyFileContentsOrError`, `copyDirectoryWithContentOrError`. Lookups where "not found" is normal (`findFileOrError`, `flattenSegmentsOrError`) succeed with null. Queries (`exists`, `isFile`, `isDirectory`, `canRead`, `canWrite`, `getLength`, `lastModified`) are unchanged. Kotlin only (`kotlin.Result`). The old functions are `@Deprecated` default methods of `BaseFileManager` built on the new ones (custom managers implement only the `…OrError()` set). Only provider and file system calls are turned into failures; wrong use of the API still throws. `ResultApiTest` (24 cases) checks the failure types; the existing tests still use the deprecated wrappers.* **Return `Result<T>` instead of `null`/`false`.** Today a `null` from `create()`, `getInputStream()`, `fromUri()` etc. can mean "doesn't exist", "no permission", "provider refused" or "IPC failed", and the reason only goes to logcat. A `Result` carries the exception, so callers can tell these apart and show a useful message. Things to decide: (1) which calls change: likely anything that can fail for an outside reason (create, delete, streams, copy, fromUri, listFiles), while plain queries (`exists`, `isFile`, `getLength`) can stay as they are; (2) the failure types: probably a small exception hierarchy (not found, no permission, invalid name, provider error), with `InvalidFileNameException` (B27) becoming one of them instead of being thrown; (3) Java callers: `kotlin.Result` is an inline class, so functions returning it get mangled names and are awkward to call from Java. If Java support matters, use a custom sealed result type instead. Note: `java.io.File` itself returns `false`/`null` (`mkdir()`, `listFiles()`), it's `java.nio.file.Files` that reports failures with exceptions (`IOException`, `NoSuchFileException`, `AccessDeniedException`). |

## 4. Tests

Instrumented tests live in `fsaf/src/androidTest`. They run against **test DocumentsProviders
bundled in the test APK**, so there's no UI and no permission dialogs:

```
ANDROID_SERIAL=<emulator serial> ./gradlew :fsaf:connectedDebugAndroidTest
```

- `PathIdDocumentsProvider`: path-based IDs (`root:a/b`), like ExternalStorageProvider. The test
  tree is the subfolder `root:base`, like a user picking `primary:Download`.
- `OpaqueIdDocumentsProvider`: opaque IDs (`doc42`), like Downloads or cloud providers.
- Most test classes are parameterized over `Backend` (`SafPathIds`, `SafOpaqueIds`, `RawFiles`),
  so all backends must behave the same.
- The providers run in their own process (`:docs`), so every call is a real binder IPC. Tests
  reset them and read their stats through `ContentResolver.call()` (`ProviderControl`).
- The providers count IPC calls. `PerformanceTest` asserts call budgets (deterministic) and logs
  timings under the `FSAF_BENCH` logcat tag.
- Like several real providers, the test providers don't truncate on plain `"w"`, and they create
  `name (1).ext` when a name is already taken. Like ExternalStorageProvider, the path-ID provider
  also replaces FAT-invalid characters with `_` on create (B27).
- The test app and the providers share a uid, so Android never enforces URI grants on them.
  `TestEnvironment.revokeWritePermission()` therefore also switches the provider to read-only:
  write opens throw a `SecurityException`, like they do for a real app whose grant was revoked.
- Possible future addition: tests against the real ExternalStorageProvider. An instrumented test
  can call it directly after `UiAutomation.adoptShellPermissionIdentity(MANAGE_DOCUMENTS)` (that's
  how B27 was verified), with no picker UI. FSAF's own `canRead()`/`canWrite()` checks URI grants,
  which shell permissions don't give, so those would need care.

### Which test reproduces which finding

Baseline (2026-10-18, before any fixes): **67/108 passing**.
After the first batch of small fixes (B2, B3, B5–B8, B11–B13, B15–B18, B24): **93/120 passing**.
After the lookup rewrite (B4, B10, P1–P3, P5, P6, P8, P9): **113/120 passing**.
After the snapshot rewrite (B23, T5; test providers moved to their own process): **133/139 passing** (failures: B25 ×3, P4 ×2, B22 ×1).
After the create/copy fixes (B19, B22, B25, P4): **148/148 passing**.
After removing bad-symbol replacement (B26): **169/169 passing** (+ `SpacesInNamesTest`).
After the threading fixes and removing the global lock (T1–T4): **173/173 passing**, 3 runs in a row.
After B9, P7 and T7: **181/181 passing**, 3 runs in a row. New tests were checked to fail on the old code (B9, T7).
After B27: **196/196 passing**, 3 runs in a row (+ `InvalidFileNamesTest`).
After B1, B14, B28, P10 and P11: **211/211 passing**, 3 runs in a row (+ `PlainDocumentUriTest`, `BaseDirectoryTest`). New tests were checked to fail on the old code.
After B29: **212/212 passing**, 3 runs in a row (+ `PathComparisonTest`, which had 5 wrong answers on the old code).
After T6 and B20: **215/215 passing**, 3 runs in a row.
After B21: **222/222 passing**, 3 runs in a row (+ `EqualityTest`).
After A1 (`Result` API): **246/246 passing**, 3 runs in a row (+ `ResultApiTest`; the existing tests run through the deprecated wrappers).
After migrating the tests to the `Result` API, `createSnapshotOrError()` and making `SAFHelper` internal: **252/252 passing**, 3 runs in a row (+ `DeprecatedApiTest` for the wrappers, − the `findManyFilesInDir` test). The demo app (`fsaf_test_app`) was migrated too and its full manual suite passes on the emulator against the real ExternalStorageProvider (2026-10-19).
Every remaining failure is one of the open findings below.

| Finding | Failing test(s) | Backends |
|---------|-----------------|----------|
| ~~B2~~ | fixed | |
| ~~B3~~ | fixed | |
| ~~B4~~ | fixed | |
| ~~B5~~ | fixed | |
| ~~B6~~ | fixed | |
| ~~B7~~ | fixed | |
| ~~B8~~ | fixed | |
| ~~B10~~ | fixed | |
| ~~B13~~ | fixed | |
| ~~B17~~ | fixed | |
| ~~B22~~ | fixed | |
| ~~B23~~ | fixed | |
| ~~P1~~ | fixed | |
| ~~P2~~ | fixed | |
| ~~P3~~ | fixed | |
| ~~P4~~ | fixed | |
| ~~B25~~ | fixed | |

`B1_listFiles_largeMixedDirectory_directoriesFirst` stays as a regression guard for the directories-first order. `ConcurrencyTest` guards T1–T5 now that the global lock is
gone.

### Numbers (emulator, SAF path IDs)

| Operation | Before: time / calls / rows | After lookup rewrite: time / calls / rows |
|-----------|-----------------------------|-------------------------------------------|
| 100× `exists()` in a 2,000-entry dir | **5,550 ms** / 200 / 200,100 | **12 ms** / 100 / 0 |
| `getLength()` of one file in a 2,000-entry dir | 56 ms / 2 / 2,001 | 0.3 ms / 1 / 0 |
| `exists()` 5 segments deep | 0.6 ms / 5 / 5 | 0.2 ms / 1 / 0 |
| `exists` + `isFile` + read | 0.9 ms / 7 / 6 | 0.7 ms / 4 / 0 |
| `delete()` | 0.7 ms / 5 / 4 | 0.4 ms / 2 / 0 |
| `fromUri` + `isDirectory` + `getName` | 0.4 ms / 4 / 0 | 0.6 ms / 1 / 0 |
| copy 66 entries into SAF | 115 ms / 557 / 822 | 162 ms / 443 / 0 → after P4: **67 ms / 129 / 0** (66 creates + 60 opens + 3 checks) |

After P7, `PerformanceTest.P7_openStreams_benchmark` (read + write 200 already listed files, both
ID kinds): **800 → 400 provider calls, 225–265 ms → 88–124 ms**. The removed permission checks were
binder calls to system_server, which the providers can't count, so they show up only in the time.

Opaque-ID providers can't use the fast path: lookups there still list each directory on the path,
so their numbers are unchanged apart from `delete()` (4 → 2 listings) and `fromUri` (4 → 1 query).

The path-ID assumption was checked against the real ExternalStorageProvider on the emulator
(2026-10-18): querying `tree/primary:Download/document/primary:Download/dir/sub/a.txt` returns the
file in one query, and a missing file throws `IllegalArgumentException`, which
`SAFHelper.queryDocument()` treats as "doesn't exist".

B15, B16 and B18 (fixed)
have no tests: B15/B16 need an Activity, and B18 is a log message. Tests added with fixes (B11, B12, B24,
`snapshot_rootExists`) were checked to fail on the old code.
