# vendored AARE `aap` module

Source from [prototux/AARE](https://github.com/prototux/AARE) (GPL-3.0-or-later).
Pinned to upstream tag `v1.5.0`.
Protobuf definitions credit aasdk (see `NOTICE.md`).

AADisplay uses this library as the phone-side Android Auto Projection (AAP) protocol
stack so VirtualDisplay can reach the car **without** hooking `gearhead`.

Local overlays (kept across syncs):
- `AapSession`: USB stale-tail drain (`drainStale` / `versionTimeoutDefer` /
  `scheduleVersionCheck` / `reachedHandshake`), audio write-queue stall log +
  `oldestQueueWaitMs` (read by the phone stall monitor), slow ping-ack diagnostic,
  Android CFS thread-priority boost for reader/writer.
- `FrameIo`: the stale-tail discard side of the USB drain above.
- `Cryptor`: TLS nonce diagnostics (replay / NONCE-GAP / desync classification).
- `MediaChannels`: `VideoChannel.onVideoFocusMode` +
  `PROJECTED_NO_INPUT_FOCUS` → re-request full `PROJECTED`.
