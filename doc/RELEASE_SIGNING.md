# Release signing

One line: *a release APK is signed with the release key, pinned to a server, and installs
over the previous build — and a build that cannot do all three fails instead of shipping.*

---

## 1. What a release build needs

Three things, and the build refuses to pretend it has them:

| input | property | environment | why |
| --- | --- | --- | --- |
| keystore file | `-PkeystoreFile=` | `VYZORIX_KEYSTORE_FILE` | the key that identifies the app to the platform |
| store password | `-PkeystorePassword=` | `VYZORIX_KEYSTORE_PASSWORD` | — |
| key alias | `-PkeyAlias=` | `VYZORIX_KEY_ALIAS` | — |
| key password | `-PkeyPassword=` | `VYZORIX_KEY_PASSWORD` | — |
| cloud base URL | `-PcloudBaseUrl=` | `VYZORIX_CLOUD_URL` | where the agent connects |
| pinned server key | `-PserverPublicKey=` | `VYZORIX_SERVER_KEY` | the device's only trust anchor; compiled in |
| TLS pins | `-PtlsPins=` | `VYZORIX_TLS_PINS` | SPKI sha256 pins for the cloud host; empty leaves the transport unpinned (server-served pins still apply) |
| cloud URL override | `-PallowCloudUrlOverride=` | `VYZORIX_ALLOW_CLOUD_URL_OVERRIDE` | lets the exported launcher rewrite the cloud URL from an intent; development only, off by default |

The last two are not optional for a release: `requireCloudConfigForRelease()` fails the
build without them, because there is no way to add a trust anchor to an APK after it is
built.

## 2. Build it

```bash
export VYZORIX_KEYSTORE_FILE=/path/to/vyzorix-release.jks
export VYZORIX_KEYSTORE_PASSWORD=… VYZORIX_KEY_ALIAS=vyzorix VYZORIX_KEY_PASSWORD=…
export VYZORIX_CLOUD_URL=https://api.example.net
export VYZORIX_SERVER_KEY="$(cat server-public-key.pem)"

./gradlew :app:verifyReleaseSignature -PrequireSigning \
  -PappVersionCode=1234 -PappVersionName=1.2.3
```

`verifyReleaseSignature` depends on `assembleRelease`, then runs `apksigner verify
--print-certs` on the result and fails if the APK does not verify. It prints the signer so
the build log records which key produced the artefact:

```
signed: app-release.apk (7337329 bytes, CN=Vyzorix, OU=Mobile, O=Vyzorix, L=Nairobi, C=KE)
```

`-PrequireSigning` is what makes a *missing* key an error. Without it a checkout with no
keystore still produces an unsigned release APK, which is what `gate` and local
verification use — but an unsigned release cannot be installed over anything, so a release
pipeline must pass the flag.

## 3. Why `apksigner` and not a file check

A `minSdk 26` build is signed with the v2/v3 APK Signature Scheme and carries **no**
`META-INF/*.RSA` block. A check for that block reports a correctly signed APK as unsigned
— it did, the first time this task was written. `apksigner` is the authority.

## 4. What "in place" means

An update succeeds only when the new APK is signed by the **same key** as the installed
one. That is the property a release pipeline depends on, so verify it once per device:

```bash
adb install -r app-release.apk                       # versionCode 1234
adb shell dumpsys package com.vyzorix.agent | grep -E 'versionName|firstInstallTime|lastUpdateTime'
# build again with -PappVersionCode=1235, then
adb install -r app-release.apk
adb shell dumpsys package com.vyzorix.agent | grep -E 'versionName|firstInstallTime|lastUpdateTime'
```

`firstInstallTime` must stay the same and `lastUpdateTime` must move: that is an in-place
update, not a reinstall. A `INSTALL_FAILED_UPDATE_INCOMPATIBLE` instead means the keys
differ — usually a debug build still installed, or a release signed with another key.

## 5. Where the key lives

Never in the repository. For CI, the four values above are repository secrets with the
same names as the environment variables. On a workstation they come from a file the
developer sources, or from `-P` properties for a one-off build.

The release keystore is `vyzorix-release.jks` (PKCS#12, alias `vyzorix`). Losing it means
every installed device must uninstall before updating, so it is backed up outside the repo
and the backup is the thing to guard.
