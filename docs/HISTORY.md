# History, backup and timestamps

## Safe handover

Keep Android's existing Bluetooth bond. Finish a sync in the outgoing app, make sure
its readings are present, then stop it and deny its Nearby devices permission.
Only then grant permission and enable collection in the incoming app. Reverse those
steps to go back. Collection may consume an interval that the other app will never
receive. A switch of apps cannot put the records back on the ring.

Do a short daytime trial first. Compare timestamps against a known event recorded on
the phone, check the end of the history window and make a backup before relying on
overnight coverage. No simultaneous collection mode has been validated.

## What is stored

Each received history page is keyed by ring, channel and full wire bytes, including
the header and checksum. The `raw_history` table contains the original frame, opcode,
first counter when present, phone receipt time in UTC milliseconds (second precision),
firmware if supplied by the ring, decoder version, both time origins and the time
evidence available at receipt. For decoded vital pages, `motion30s` holds the five
unsigned motion bytes per epoch, in record order. The summary tables retain their
existing keys and summed motion. Optical pages are retained for future decoding.

One Room transaction saves the page and its usable rows before any acknowledgement.
A duplicate delivery uses the same archive key. Different channels can provide
different fields for the same reading, so a second raw page need not add another
physiological sample. Counts of new vital and sport rows exclude repeats. A failed
write or interrupted acknowledgement may leave locally committed data even when
the sync is shown as incomplete.

A damaged checksum stops the transfer without acknowledgement. A checksummed
empty, unsupported or implausibly future page is quarantined before acknowledgement,
and the sync remains incomplete. Missing channel replies, truncated end markers and
timeouts are failures. Unknown data is available in the backup for inspection,
without being treated as clinical measurements.

## Storage and retention

Room migration 6 to 7 adds the archive and its index. Older summaries are unchanged.
A raw page or five motion values cannot be reconstructed from a historical sum.
Backup format 2 adds `raw_history.jsonl` to the existing manifest checks. The payload
and motion fields are Base64. Version 1 backups can still supply their summaries.
Use a full backup for migration. CSV and Health Connect each omit some stored fields.

For a continuously populated 150-second channel there are 576 records per day.
The 23 payload bytes and five extra motion bytes per record total about 15.75 KiB
per day, or 5.6 MiB a year, per channel. These are estimates of the vital bytes
alone. Headers, metadata, indexes, summaries, optical pages, sports, phone readings,
backups and SQLite working space add to them. Retain free space on the phone.

The local archive has no automatic age or size purge. Pausing collection stops growth
from new downloads. Backup rotation applies to backup files only. Before clearing
app data or uninstalling, make a backup and verify it on a separate installation
with collection disabled. Clearing app data removes the entire local archive,
including any unexported rows. There is no selective raw-page deletion control.

## Time confidence

The wire cursor and record origin are independent. An install keeps its configured
record origin. Fresh installs use the origin matching the 1,049-record capture in
`RingClockTest`. A vital within ten minutes before receipt can corroborate that
origin. The app never moves it automatically. Old data alone, a future outlier,
optical samples and sport readings cannot establish timing. Legacy automatic
calibration flags are ignored. Every ring with stored vital or sport rows needs
matching non-quarantined vital evidence before Health Connect export can proceed.
A ring with only old rows can therefore hold export until a fresh sync.

A recent reading is a consistency check, not proof of every historical timestamp.
The four-hour discontinuity described in [the protocol notes](PROTOCOL.md) remains
unresolved. Quarantined pages need separate review before reprocessing. There is
no per-segment clock correction tool. UTC counter arithmetic crosses UK daylight
saving boundaries without applying a second timezone offset.

## Verification

`ArchiveSessionTest` uses synthetic transport sequences, including firmware labels
FR05.005, FR05.010, FR05.012, unknown and absent. Labels check metadata retention
under both candidate origins. They do not certify those firmware releases.
`RawHistoryMigrationTest` requires an Android device or emulator. It creates a
disposable v6-shaped database and reopens it after a simulated interruption between
commit and acknowledgement. It does not use a paired ring.
