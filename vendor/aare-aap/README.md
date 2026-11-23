# vendored AARE `aap` module

Source from [prototux/AARE](https://github.com/prototux/AARE) (GPL-3.0-or-later).
Pinned to upstream tag `v1.6.0`.
Protobuf definitions credit aasdk (see `NOTICE.md`).

AADisplay uses this library as the phone-side Android Auto Projection (AAP) protocol
stack so VirtualDisplay can reach the car **without** hooking `gearhead`.

Local overlays (kept across syncs):
- `AapSession`: USB stale-tail drain (`drainStale` / `versionTimeoutDefer` /
  `scheduleVersionCheck` / `reachedHandshake`), audio write-queue stall log +
  `oldestQueueWaitMs` (read by the phone stall monitor), slow ping-ack diagnostic,
  Android CFS thread-priority boost for reader/writer.
- `FrameIo`: the stale-tail discard side of the USB drain above (discards logged
  through the session's `AapLog`).
- `Cryptor`: TLS nonce diagnostics (replay / NONCE-GAP / desync classification).
- `MediaChannels`: `VideoChannel.onVideoFocusMode` +
  `PROJECTED_NO_INPUT_FOCUS` → re-request full `PROJECTED`.
- `MediaChannels`: `MediaSinkChannel.canSend()` time gate — a full ack window
  un-acked for `ackStallMs` promotes to ackless. The count-only `noteAttempt`
  never advances once the window gates the attempts, so a head unit that never
  acks (newer protocol versions) parked the video stream forever (2026-11-15
  field case: no acks, 8-frame drop loop, key-frame flood). Merged with the
  v1.6.0 session-id ack accounting (both gate the same window).
- `MediaChannels`: `sendData` / `AudioChannel.sendPcm` carry the session's
  `onDropped` hook (write-queue drop-to-live un-acks the window on the way out).
- `AapSession` `ServiceChannel.sessionAttached`: the v1.6.0 `AudioChannel.config` getter reads
  `session` (1.6 heuristic), but the service discovery callback returns channels the session only
  attaches **after** it returns — a `config` read in that window (AADisplay binds its audio egress
  there) crashed the whole session on the lateinit. The guard makes the pre-attach read safe.
  (2026-11-23 field case: new build, Google DHU, session died at discovery → black screen.)
