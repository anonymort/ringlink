# RingConn BLE protocol — the parts RingLink uses

Credit: nearly all of this was worked out by
[OpenCircuit](https://github.com/perezjuanj/OpenCircuit) (MIT). This file records what RingLink
depends on, plus what this project verified or added independently.

## Transport

| Role | UUID | Handle |
|------|------|--------|
| Data service | `8327ad99-2d87-4a22-a8ce-6dd7971c0437` | 0x0800 |
| Write (commands) | `8327ad98-2d87-4a22-a8ce-6dd7971c0437` | 0x0802, write **with response** |
| Notify (everything back) | `8327ad97-2d87-4a22-a8ce-6dd7971c0437` | 0x0804, CCCD 0x0805 ← `01 00` |

## Framing — the two directions are not symmetric

- **Commands** are sent **verbatim** and are **not** checksummed; they end in a literal `0x00`.
  Appending an XOR trailer produces frames the ring silently ignores.
- **Responses** are `[respid][payload…][xor]`, `respid = command ^ 0x80`.
- **Exception:** `0x50` end-of-history frames carry **no** XOR trailer. A strict validator rejects
  precisely the frame that signals completion.

## Authentication

Per connection, keyed only on the ring's own MAC — no cloud key, no account:

```
host → 01 00 00
ring → 81 00 <challenge> <xor>
host → 01 01 <r0> <r1> <r2> 00      where r = SM3(V || challenge)[29:32]
                                    and   V = mac[3] ^ mac[4] ^ mac[5]
```

`BluetoothDevice.getAddress()` returns the octets in the order the algorithm expects — no reversal.
An LE bond is also required: unbonded centrals get the handshake but every data command is dropped.

**Verified on Gen 3 (FR05) by this project.** Two auth responses captured from the vendor app
(`85 D7 2F` and `EC 21 1A`) are reproduced by exactly one key byte, confirming the Gen 2 algorithm
carries over unchanged. Covered by unit tests.

## History sync

```
per channel (0x00 sleep, 0x03 all-day, 0x02 sport):
  02 00 <cursor:4 BE> <channel> 01 00     → 82 …   (byte[1]==0xff ⇒ nothing to drain)
  07 00 00                                          kick the stream
  then, for every frame that arrives:
    0x4c page → persist → cc 00 00
    0x47 page → archive original bytes → c7 00 00
    0x4d page → persist → cd 00 00
    0x11 heartbeat      → 91 00 00
    0x87/0x10 new header→ 07 00 00
  finish on a complete 0x50 frame. Silence means an incomplete transfer.
```

**Treat history as a destructive read.** The observed behaviour is consistent with a shared
resume pointer. A second app may never see pages the first has collected. Keep one active
collector. RingLink commits the whole frame and any decoded rows in a single Room transaction
before acknowledging it. See [History, backup and timestamps](HISTORY.md).

**Counter origins.** Capture notes for FR05 report two constants 14,400 seconds apart.
One sample made the newest record appear four hours in the future under `1577808000`,
while `1577793600` put it 3.6 minutes before collection. A separate 1,049-record capture
in `RingClockTest` favours `1577808000`. The sync-open cursor matched the capture time under
`1577808000`. The discontinuity below remains unexplained.

Wire cursors use `unix_seconds − 1577808000`, big-endian. The record origin is an independent
setting. The app keeps existing record origins and defaults to `1577808000` on a new install.
It never shifts the archive to fit an old or future sample. Vital timestamps need fresh evidence
from each ring before export. Optical and sport counters cannot establish that evidence.

## Records

**`0x4c` epoch — 23 bytes, one per 2.5 minutes** (counter step `0x96` = 150 s):

| Offset | Meaning |
|--------|---------|
| 0..3 | `u32` big-endian counter — a **whole 32-bit number**, not a delimiter plus 24 bits (the leading `0x0c` rolls to `0x0d` in late 2026) |
| 4 | heart rate, bpm (< 30 is the "unmeasured" sentinel) |
| 5 | HRV / RMSSD, ms |
| 6 | confidence |
| 7 | respiratory rate × 8 |
| 8 | SpO₂ % — **or** a layout tag (`0x11`/`0x12`/`0x13`) on activity epochs |
| 9 | marker (~`0x0a`) |
| 10..14 | five 30-second motion counts |
| 15..22 | five 12-bit magnitudes + a 4-bit flag (semantics unknown) |

Layout is discriminated structurally, not by value, so a genuine desaturation is not mistaken for a
sentinel.

**Byte 4 on ACTIVITY rows is heart rate, not steps.** Another reading of the layout has `[4:6]` as
a little-endian step count on exactly these rows. Measured against real data from a Gen 3, it is
not: ACTIVITY and SLEEP_VITALS epochs alternate every 150 s and their values run continuously
across the boundary (105 → 106 → 102 → 105), which a step count cannot do — it would read
105 → 0 → 106 → 3. Across 1374 samples the range is 64–147 with a mean of 97, which is a pulse.
Worth re-checking on other firmware, since the two layouts are discriminated structurally.

**The charging case is seen only through the ring.** It has no radio of its own; a docked ring
reports it in descriptor byte `[17]`: low 7 bits are the case's charge, bit `0x80` means the case is
plugged in, and `0xff` means the ring is out of the case. This matches OpenCircuit's in-case A/B
captures and the vendor app's two case fields, `chargingCasePower` and `chargingCaseCharging`.

**State only flows inside a session.** On a Gen 3 the ring sends no descriptor at all after a bare
connection — not on request, not spontaneously — until a session is open. RingLink therefore
asks with `07 00 00`, then `d0 00 00` when collection is allowed. Failed telemetry requests
never start a history transfer. The effect of a bare fetch on every firmware's history pointer is
uncertain, so protected hours also gate status refreshes.

Measured on a Gen 3 (FR05.010 and again on FR05.012): after authentication `d0 00 00` drew no answer
in 6 s, while `07 00 00` returned a `0x87` descriptor within a second — with no sync session open —
and descriptors then kept arriving every one to two minutes for as long as the link held. So it is
`07`, not a full sync, that wakes a Gen 3's telemetry. `d0` is kept second because other firmware
is documented to answer it.

**`0x10` / `0x87` descriptor — 19 bytes**, streamed every 30–60 s with no sync session needed:
battery % at 1, state at 2 (`0x04` = charging), steps `u16` at 4, two skin-temperature channels in
0.1 °C at 6 and 8, battery mV at 14, charging-case byte at 17.

**`0x47` pages** are a sparse 15-minute optical/perfusion trend (30 × 10-bit samples per record) —
about 50× too slow for a pulse. Stored in full before acknowledgement.

## Device commands

| Meaning | Bytes |
|---------|-------|
| Vibrate (Gen 3) | `0B 03 01 64 00` |
| Find-My-Ring LED on / off | `24 01 00` / `24 00 00` |
| Live HR mode / SpO₂ mode | `06 01 00` / `06 02 00` (needs `d0 00 00` first) |
| Poll live sample | `95 00 00` (no faster than ~2 s) |

The vibrate command is not in any public protocol documentation. It was captured by
[RingVibe](https://github.com/zazaulola/lsposed-ringconn-notification-vibrator) by logging the
vendor app's own writes at the moment it buzzed the ring, then confirmed by replay.

## Standard Bluetooth alongside the vendor service

The ring also exposes the ordinary **Device Information Service** (`0x180a`): manufacturer `0x2a29`,
model `0x2a24`, serial `0x2a25`, firmware `0x2a26`, hardware `0x2a27`. Reading it involves no vendor
command at all, and it is the only trustworthy way to identify the hardware — the generation is
otherwise inferred from an advertised name the user can change.

## Not on the wire

Sleep stages, stress/readiness scores and the nightly respiratory summary are **computed by the
vendor app**, not transmitted. Skin temperature appears only in the live descriptor, never in the
bulk history.

**Open: a measured 4-hour discontinuity.** Over three days of continuous wear (the ring never came
off) the counter sequence contains a 14552-second break, which decomposes exactly as 14400 s (4 h)
plus one ordinary 152 s epoch. Independently, between two syncs 42.798 h apart the counter advanced
only 38.796 h — a 4.002 h deficit the same event accounts for to within seconds. Records either side
of it need anchors 4 hours apart, which is exactly the gap between the two "rival" epoch constants:
both are right, for their own side of the break.

What is *not* established is the mechanism, and therefore the correction. A ring that stopped
recording for four hours explains the break in counters but not the deficit; a ring whose clock
froze for four hours explains the deficit but not the break. Until one of those is confirmed, no
automatic compensation is applied — shifting health data by four hours on an unproven sign would be
worse than leaving a known, documented seam. Counters are stored raw, so a correction can be applied
retroactively once the mechanism is known.

**Skin temperature is live-only.** It appears in the `0x10`/`0x87` descriptor at `[6:8]` and
`[8:10]` in 0.1 °C, streamed while connected, and never in the bulk history — so it exists only for
periods the phone was actually connected to the ring.

**Nor is sleep itself.** Channel `0x00` is conventionally called the "sleep" channel, but the ring
streams it continuously: across 43 hours of measured data its epochs are contiguous day and night,
and the SpO2-bearing ones are spread evenly over all 24 hours. Contiguity on that channel therefore
says nothing about whether anyone was asleep — deriving sessions from it produced a 32-hour "night".
Nothing in the protocol marks a sleep period.
