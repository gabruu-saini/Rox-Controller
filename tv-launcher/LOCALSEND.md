# Receive files on a Rox TV

Open **Quick settings → Receive Files (LocalSend)** on the TV, or **More → Advanced → Receive Files on TV → Start** on a paired phone. If Android blocks opening the screen from another app, return to the TV launcher first. Pick the displayed TV name in LocalSend. Check the sender, filename, count and total size on the TV before moving focus from **Decline** to **Accept**.

**Use only a trusted network.** Rox advertises the [LocalSend v2 upload protocol](https://github.com/localsend/protocol) as version 2.1 over **unencrypted HTTP**, not HTTPS. Anyone able to observe the connection could read the contents. The sender's display name is not proof of identity. This is a receiver, not a reverse-download server or a browser share.

- Discovery uses UDP multicast on 224.0.0.167:53317. HTTP on TCP 53317 supports `GET /api/localsend/v2/info` and POST requests to `register`, `prepare-upload`, `upload` and `cancel` under the same prefix. Multicast may be unavailable on isolated Wi-Fi networks.
- The existing paired phone server has separate, authenticated POST controls: `/api/localsend/start` and `/api/localsend/stop`. Starting reception does not approve files.
- Each window handles one batch of up to 100 files (256 KiB metadata limit). The TV waits up to 90 seconds for a decision. It binds single-use file permissions to the approved session and peer, checks declared sizes and optional SHA-256 hashes, and reserves 128 MiB of free space. Nested names are flattened, unsafe paths rejected and existing files never deliberately replaced.
- Files go into the TV app's external files directory under `Download/Rox/`, not the shared Downloads library. Uninstalling the launcher removes app storage. **Use as wallpaper** imports a JPEG copy of the first supported image (JPEG, PNG or WebP) into the wallpaper album. **Done** leaves the album unchanged.
- Closing the screen or cancelling stops reception and removes partial files; already completed files remain. The listener also closes after five minutes without activity or a short grace period after the final transfer. Discovery traffic does not reset the idle timer.
