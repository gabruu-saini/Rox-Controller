# Receive files on a Rox TV

Open **Quick settings → Receive Files (LocalSend)** on the TV, or **More → Advanced → Receive Files on TV → Start** on a paired phone. If Android blocks opening the screen from another app, return to the TV launcher first. Pick the displayed TV name in LocalSend. Check the sender, filename, count, total size, and **Save to** destination on the TV before moving focus from **Decline** to **Accept**.

**Use only a trusted network.** Rox advertises the [LocalSend v2 upload protocol](https://github.com/localsend/protocol) as version 2.1 over **unencrypted HTTP**, not HTTPS. Anyone able to observe the connection could read the contents. The sender's display name is not proof of identity. This is a receiver, not a reverse-download server, file manager, or general write/delete API.

## Protocol and Limits

- Discovery uses UDP multicast on `224.0.0.167:53317` while the receive screen is visibly open (discovery turns off immediately when closed). HTTP on TCP `53317` supports `GET /api/localsend/v2/info` and `POST` requests to `register`, `prepare-upload`, `upload`, and `cancel` under the same prefix. Multicast may be unavailable on isolated Wi-Fi networks.
- The paired phone server has separate authenticated `POST` controls: `/api/localsend/start` and `/api/localsend/stop`. Starting reception does not approve files and never selects a public destination remotely.
- Each window handles one approved batch of up to **100 files** (**256 KiB** metadata limit, **512 MiB** per file, **1 GiB** total per batch). The TV waits up to **90 seconds** for a decision, **30 seconds** sender socket timeout, **5 minutes** of inactivity, and a **3 second** completion grace period. Discovery traffic does not reset the idle timer.
- Single-use file tickets are bound to the approved session and peer. Declared lengths and optional SHA-256 digests are verified in app-private staging before export, with a **128 MiB** free-space reserve on both staging/private storage and any chosen shared destination.
- Nested sender labels are flattened to a single NFC-validated basename; unsafe paths, encoded traversal disguises (`%2f`, `%5c`, `%2e`, `%00`), bidi/format controls, and symlinks are rejected. Existing files are never overwritten (non-clobbering suffixes `1-name` … `999-name` are used instead).

## Destinations and Storage Lifetime

The launcher never requests broad storage permissions (`MANAGE_EXTERNAL_STORAGE` / public write grants) and never writes directly to public storage from the app process:

| Destination ID | Displayed Folder | Actual Target Path (via `tvd`, `UID 2000`) |
|---|---|---|
| `private` (default) | **App storage** | App-private `filesDir/Rox/received/` (Java-only, no daemon needed) |
| `download` | **Downloads/Rox** | `/storage/emulated/0/Download/Rox` |
| `pictures` | **Pictures/Rox** | `/storage/emulated/0/Pictures/Rox` |
| `usb:<UUID>` | **USB `<UUID>`/Rox** | `/storage/<UUID>/Rox` (only when cross-checked as a writable mounted USB volume) |

- Every accepted file is written to an exclusive per-session staging file under `filesDir/Rox/staging/`, `fsync`'d, digest-checked, and committed into `filesDir/Rox/received/` **before** any export attempt. Temporary staging space is needed during transfer and export.
- When **Downloads/Rox**, **Pictures/Rox**, or **USB `<UUID>`/Rox** is selected, the launcher streams the verified file over authenticated loopback (`127.0.0.1:8080`, `X-Tvd-Secret`) to the `UID 2000` Rust `tvd` daemon, which validates mount identity and writes via descriptor-anchored `openat(..., O_NOFOLLOW | O_EXCL)`.
- When `tvd` is absent (for example on `x86_64` emulators or older daemons), the picker shows **App storage only · tvd unavailable** and keeps transfers in app-private storage.
- If a shared destination fails (`EPERM`, `EACCES`, read-only media, USB removal, insufficient space, or busy daemon), the verified copy stays safely in **App storage** and the completion screen reports the fallback (e.g., *Shared folder unavailable · Saved in app storage* or *USB removed · Saved in app storage*).
- If the loopback reply is lost after all bytes were sent, the private original is preserved and the TV warns: *Saved in app storage. Check the chosen folder for another copy.* Transfers are never silently replayed.
- Files in `filesDir/Rox/received/` persist across dismissal until you delete app data or uninstall the launcher. Earlier files saved in external app files by older versions are left untouched.

## Wallpaper Preview and Cleanup

- **Use as wallpaper** imports a resized JPEG copy of the first supported image (JPEG, PNG, or WebP) in original offer order into the wallpaper album. **Done** leaves the album unchanged.
- When a shared destination succeeds, a private preview copy is held in a dedicated staging subdirectory (`staging/preview-*`) so the 3-second listener cleanup does not remove it before you decide; it is cleaned up on **Done**, pause, install completion, or the next safe startup.
- Closing the screen or cancelling stops reception, closes active sender and loopback export sockets, and deletes in-progress partials; already committed files remain.
