# MCB (MaxCloner Backup) — Format Specification v1.0

Status: **implemented and tested in `backup-core` (M1)**. Reference implementation: `backup-core/src/main/kotlin/com/maxcloner/backup/`.
Golden files that every future build must still read: `backup-core/src/test/resources/golden/v1/`.

All integers are big-endian. "Hex" = lowercase hexadecimal text. Text is UTF-8.

## 1. Layout of a backup set

```
<backup-set>/
  repo.mcr                      backup-set header (JSON, plaintext, contains only wrapped keys)
  snap-<id>/                    one snapshot (full; incremental is added in M3 without a major bump)
    seg-000001.mcb … seg-N.mcb  data segments
    manifest.mcm                encrypted manifest
    COMPLETE                    authenticated completion marker  (written LAST)
```
A snapshot without `COMPLETE` is **incomplete** and is never offered for restore.
Files are only ever created, never modified in place; a failed run removes only its own `snap-<id>/`.

## 2. `repo.mcr` — backup-set header

JSON object:

| field | meaning |
|---|---|
| `magic` | `"MCBR"` |
| `formatMajor`, `formatMinor` | format version that created it |
| `repoId` | 16 random bytes (hex); part of every key derivation |
| `createdAt` | ms since epoch |
| `kdf` | `{alg:"pbkdf2-hmac-sha256", iterations, salt(hex 16 B)}` |
| `wraps` | list of `{type:"password"\|"recovery", nonce(hex 12 B), ct(hex)}` — the 256-bit data key (DEK) sealed with AES-256-GCM |

* Password KEK = PBKDF2-HMAC-SHA256(NFKC(password) as UTF-8, salt, iterations, 32). Default **600 000** iterations; a reader refuses < 100 000 unless explicitly allowed (tests only).
* Recovery key = 160 random bits shown as 8 groups of 4 Base32 characters; KEK = HKDF-SHA256(ikm = key, salt = repoId, info = `"MCB1 recovery"`).
* Wrap AAD: password → `"MCB1 wrap|password|<repoId>|pbkdf2-hmac-sha256|<iterations>|<salt>"` (binds the KDF settings, so lowering the iteration count in the file makes unlocking fail); recovery → `"MCB1 wrap|recovery|<repoId>"` (independent of the password settings, so it survives a password change).
* Changing the password re-wraps the DEK only; no backup data is re-encrypted.
* The DEK never appears in the file in clear.

## 3. Block streams (segments and manifest)

A stream is `header(44 B)` · `block*` · `trailer block`.

```
header: magic(4) "MCBS" (segment) | "MCBM" (manifest) · major u16 · minor u16 · repoId(16) · snapshotId(16) · index u32
block : len u32 · ciphertext(len)            ciphertext = AES-256-GCM(plain) incl. 16-byte tag
plain : kind u8 · flags u8 · fileId u64 · blockIdx u32 · rawLen u32 · payload
kind  : 1 DATA · 2 TRAILER · 3 MANIFEST
flags : bit0 = payload is raw-DEFLATE
```
* **Key** per stream: `HKDF-SHA256(ikm = DEK, salt = repoId, info = "MCB1 " + purpose + snapshotId + index u32)` with purpose `segment` or `manifest`.
* **Nonce** (12 B) = `0x00000000 ‖ seq u64`, `seq` = 0,1,2… within the stream (a new stream has a new key, so the counter restarts safely).
* **AAD** = the 44-byte header ‖ `seq u64`. Therefore a block cannot be moved to another position, another segment, another snapshot or another backup set without failing authentication.
* **Trailer** (kind 2, payload 48 B): `dataBlocks u64 · dataBytes u64 · SHA-256(all bytes before the trailer)`. A stream that ends without a trailer is *truncated*; bytes after the trailer are rejected.
* Raw block size 1 MiB (configurable, max 4 MiB). Reader rejects any `len` above `MAX_RAW_BLOCK + 4096` before allocating (hostile length fields).
* A block is stored deflated only if that saves ≥ ~6 % (probe of the first 8 KiB first, so media/encrypted files cost almost nothing).
* A segment is closed after reaching `segmentMaxBytes` (default 256 MiB). A file's blocks are contiguous and may continue into the next segment (which restarts at `seq 0`, offset 44).

## 4. Manifest (`manifest.mcm`)

A block stream (`MCBM`, kind 3 blocks) whose decrypted, inflated concatenation is **JSON Lines**:

```
{"t":"meta","schema":1,"formatMajor":1,"formatMinor":0,"minReaderMajor":1,"minReaderMinor":0,"repoId":…,"snapshotId":…,
 "kind":"full","parent":…,"appVersion":…,"engineSchema":…,"createdAt":…,"deviceAbis":[…]}
{"t":"<logical type>", …}                      zero or more: spaces, apps, host settings (written by the app layer)
{"t":"file","id":N,"p":"rel/path","k":"f|d|l","s":size,"m":mode,"mt":mtimeMs,"h":sha256,"l":linkTarget,
 "sg":segment,"sq":firstBlockSeq,"of":byteOffset,"bl":blockCount,"u":true?}
{"t":"end","files":N,"dirs":N,"symlinks":N,"dataBytes":N,"unstable":N,
 "segments":[{"no":1,"size":…,"blocks":…,"bytes":…,"sha256":…}]}
```
* Read as a stream with a 4 MiB line limit; the whole file table is never held in memory.
* Unknown `t` values and unknown keys are preserved/ignored (forward compatibility within a major).
* `u:true` marks a file that kept changing while being read; its data is intact but not guaranteed consistent.
* Paths: relative, `/`-separated, no empty/`.`/`..` segment, no backslash/control characters, ≤ 4096 chars, segments ≤ 255 bytes. Symlink targets: relative, must not leave the tree.

## 5. `COMPLETE`

`"MCBC"` · major u16 · minor u16 · snapshotId(16) · jsonLen u32 · json · HMAC-SHA256(32), key = `HKDF(DEK, repoId, "MCB1 complete" ‖ snapshotId)`.
json: `manifestSha256`, `manifestSize`, `segmentCount`, `totalBytes`, `files`, `createdAt`.
A wrong password/forged marker fails the HMAC (`MCB-3004`) before anything else is read.

## 6. Verification levels

| level | checks |
|---|---|
| QUICK | COMPLETE HMAC · manifest size + SHA-256 vs COMPLETE · manifest authenticates and ends with `end` · file count · every segment exists with the recorded size |
| STANDARD | QUICK + every block of every segment authenticated, trailer counts/hash, whole-segment SHA-256 vs manifest |
| DEEP | STANDARD + every file decrypted and its SHA-256 and size compared with the manifest |

## 7. Versioning rules

* `formatMajor` changes only for changes an old reader cannot understand. A reader seeing a newer major (or a `minReader` above its own version) answers **“update the app”** (`MCB-4001`) and does nothing else.
* Same major, newer minor: readers must ignore unknown fields.
* `manifest schema` has its own number; older schemas are upgraded in memory by `ManifestMigrator` (a chain of steps; a missing step is `MCB-4002`, a newer schema is `MCB-4003`).
* `engineSchema` (set by the app) describes the clone-engine layout the backup came from. Restore is *logical* (the current engine re-installs each app, then app data is unpacked), so an older engineSchema is accepted with a note; a newer one needs an app update.
* Every released format keeps a committed golden backup that CI must open, verify and restore.

## 8. Not in v1.0 (planned, no major bump needed)

Incremental snapshots (`kind:"incremental"`, `parent`), APK/split de-duplication, per-block resume inside one huge file, logical record schemas for spaces/apps (written by the app layer in M2).
