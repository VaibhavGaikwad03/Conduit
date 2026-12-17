# Conduit security procedures

## Android release signing

Debug builds use Android's normal debug signing configuration. Release builds require
the keystore and alias that match the existing release or Play upload certificate.
Supply all four settings through your local shell or CI secret manager. A release
build fails when any setting or the keystore is missing.

| Environment variable | Property in `android/keystore.properties` |
| --- | --- |
| `CONDUIT_ANDROID_KEYSTORE` | `storeFile` |
| `CONDUIT_ANDROID_STORE_PASSWORD` | `storePassword` |
| `CONDUIT_ANDROID_KEY_ALIAS` | `keyAlias` |
| `CONDUIT_ANDROID_KEY_PASSWORD` | `keyPassword` |

For local development, the ignored properties file can hold the four settings.
Use Java properties syntax and use forward slashes for Windows paths. Relative
keystore paths resolve from `android/`. If any signing environment variable is
defined, all four come from the environment.

Keep keystores outside the checkout in access-controlled storage and store
passwords in a password manager or CI secret store. Restrict access to any local
properties files, clear signing variables after use, and avoid verbose logs,
build scans and shared Gradle configuration caches for signing builds. Use an
ephemeral test keystore for local signing checks.

From `android/`, build an APK with
`./gradlew :app:assembleRelease --no-configuration-cache` or an app bundle with
`./gradlew :app:bundleRelease --no-configuration-cache`. Verify an APK with
`apksigner verify --print-certs <apk>` and compare the SHA-256 signing
certificate fingerprint against the certificate expected for that distribution
channel before publishing.

## Credential exposure and rotation

1. If a release signing secret is exposed, pause publishing and check which
   distribution channels use its certificate. Audit repository and CI access.
   Scan current files and Git history with a redacting secret scanner and check
   historical filenames for signing keystores. Share findings by path, rule and
   commit ID. Keep scanner artifacts private.
2. Change exposed passwords anywhere they were reused. If a keystore could have
   been copied with usable credentials, treat its signing key as exposed.
   Changing the local keystore password leaves any copied keystore usable.
3. For a Play App Signing upload key, request an upload key reset and update CI
   after Play accepts it. For an exposed app-signing key, review Play's
   app-signing key upgrade procedure or plan an Android signing-certificate
   lineage for direct distribution where supported. Verify upgrades from each
   supported installed release before switching certificates. An unrelated key
   breaks in-place updates. Some older devices may require the previous
   certificate. See [Android app signing](https://developer.android.com/studio/publish/app-signing).
4. Coordinate cleanup of leaked copies, history and CI artifacts with the
   repository and release owners. History cleanup does not remove copies already
   downloaded. Keep the existing signing key secured until the update path is
   verified.

## Device identity migration and recovery

- **Windows** protects the original P-256 private key with DPAPI for the
  current Windows user, bound to the existing device ID. Migration verifies the
  protected value before atomically replacing the legacy JSON. Keep the same
  Windows account and DPAPI profile when recovering configuration.
- **Android** uses a non-exportable Android Keystore AES-256 key with GCM to
  wrap the original P-256 private key. Android uses secure hardware for the
  wrapping key when the device supports it. Conduit verifies the public/private
  pair, writes and reads back the encrypted record in the no-backup directory,
  then removes the legacy preference. The identity preferences are excluded
  from cloud backup and device transfer.

In-place updates preserve the device ID, public key and existing peer pins.
Protocol v4 is unchanged. Keep each installation on a build that supports
protected identities after migration. Older builds can replace the identity
when they cannot read it. If the identity cannot be opened, Conduit stops
network startup. Keep the existing files or app data and retry after restoring
access to the original profile or unlocking the device. Removing all app data
or reinstalling Android after uninstalling requires explicit re-pairing.
If a device identity key may have been copied, remove that device from every
paired peer before resetting its identity and verifying a new pairing code.
Older plaintext copies can remain in existing backups or local snapshots.
Review and secure or remove those copies according to your retention policy.
