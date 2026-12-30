# RingLink S26 local interface, version 1

## Privacy and trust

The app has no network permission. Its Android ContentProvider is off by default. The operating system and provider both enforce the RingLink signing identity. Grant only a client built and inspected by the owner. Do not distribute the private key. A differently signed Dunnits build needs a separate, same-signed Android adapter. No external deployment or internet relay is included.

The client declares `<uses-permission android:name="uk.co.mattkneale.ringlink.BRIDGE"/>` and, for package visibility, `<queries><provider android:authorities="uk.co.mattkneale.ringlink.data"/></queries>`. The owner then sets the specific package and individual scopes under Settings. Access expires in 24 hours, or immediately on revocation. Check time and active account before reauthorising. The client must discard cached data when access ends. RingLink cannot recall copies already made. The recorder, backups and charts work independently of this interface.

## Reading cached data

Query `content://uk.co.mattkneale.ringlink.data/v1/heart` through ContentResolver off the main thread. Other paths are hrv, oxygen, respiration, temperature, motion, battery, steps and sleep. No Bluetooth call is made. Each query returns only the primary ring. Vital records are withheld while clock evidence is insufficient. Reading estimates requires sleep estimation to be enabled. A missing reading means no observation.

- from and until are Unix milliseconds with an inclusive lower and exclusive upper bound. Default range is the past day. Use at most seven days per query.
- limit is 1 to 500. For incremental reads, fix until and use the last returned UTC timestamp plus 1 ms as the next from. Upsert by metric and timestamp. Re-read a recent overlap after an offline spell. Never add overlapping windows together.
- latest=1 returns the latest available observation within the requested range. Always check age. The first item in each response has no preceding interval.
- Columns are utc (ISO instant), value, unit, quality, source, gap_seconds (distance to the previous observation). Temperature uses finger channel A. Steps are worn quarters. Sleep is an estimate computed over the selected interval and can change if the window clips a night.

## Dunnits and Ambient

Use ContentResolver.call with the provider URI, method `v1.remind`, an opaque 8–80 character unique ID containing letters, numbers, underscores or hyphens, and a Bundle with `expiresUtcMs` as a Long up to 15 seconds ahead. The separate buzz grant is mandatory. Pass no event text. Cached request IDs prevent repeats while a reminder is valid. Never replay an unconfirmed, unavailable or stale alert. Delivered means Bluetooth acknowledged the writes. The wearer may not have felt them.

A companion should request only specific metrics for an explicitly enabled private summary. A shared display must default to no health information. The on-device History view remains the dashboard. No web dashboard or changes to the separate Dunnits repository are required to use RingLink.

## Data flow and deletion

```mermaid
flowchart TD
  R[Ring] -->|Standalone consent| A[Local archive]
  A --> H[History dashboard]
  A -->|Selected metrics| C[Health Connect]
  A -->|User export| F[Encrypted backup or plaintext CSV]
  A -->|Selected read scopes| B[Local provider]
  B -->|Authorised queries| D[Trusted companion]
  D -->|Separate reminder permission| P[Sleep and wear checks]
  P -->|Active link only| R
```

Grant access separately for each primary ring. Changing the set of rings or merging a backup revokes existing access. The Task pulses setting selects one to three pulses for reminders. The provider returns duplicate for a repeated live ID. Unavailable, suppressed and expired requests must be dropped. An unconfirmed result is ambiguous and must not trigger an automatic retry.

The app keeps history in private device storage until the user clears its data or uninstalls it. Removing a paired entry leaves history intact. The provider has no remote queue and makes no secondary history store. Revoke access under Settings before removing a companion. Delete its cached records, copies in Health Connect and exported files separately. Check the location of the chosen backup folder, as a document provider may sync files independently. To recover on another phone keep the backup passphrase and encrypted archive separately.
